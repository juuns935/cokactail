package cokacremote.host

import android.annotation.SuppressLint
import android.app.NotificationManager
import android.app.UiAutomation
import android.content.Context
import android.content.Intent
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.media.projection.MediaProjectionManager
import android.net.http.SslError
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.text.InputType
import android.view.Display
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.webkit.SslErrorHandler
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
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
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.security.cert.X509Certificate
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager
import kotlin.math.abs

/** Gets an answer that the activity itself does not see. */
@Suppress("DEPRECATION") // What takes its place is in a library.
class Asker : android.app.Fragment() {
    @Volatile var answer: Intent? = null
    @Deprecated("Deprecated in Java")
    override fun onActivityResult(request: Int, result: Int, data: Intent?) { answer = data }
}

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
            control = false
            password = hash
            origins = listOf("https://$NAME:$PORT")
        }
        vpn()
    }

    @After fun end() {
        activity?.close()
        context.stopService(Intent(context, HostService::class.java))
        shell("settings delete secure enabled_accessibility_services")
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
        val nobody = object : Native.Listener {
            override fun onEvent(event: Int, value: Int) = Unit
            override fun onInput(message: ByteArray) = Unit
        }
        val error = runCatching { Rtc(nobody, nowhere, false, 0, 1_000_000) }.exceptionOrNull()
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

    @Test fun theCertificateIsForTheAddressesAndKeepsItsKey() {
        start()
        val first = certificate()
        assertEquals(setOf(TestVpn.V4, NAME), first.subjectAlternativeNames.map { it[1] }.toSet())
        assertEquals(first, certificate())
        HostSettings(context).origins = listOf("https://$NAME:$PORT", "https://mac.tailnet.ts.net:8443")
        val second = certificate()
        assertTrue("mac.tailnet.ts.net" in second.subjectAlternativeNames.map { it[1] })
        assertNotEquals(first, second)
        assertEquals(first.publicKey, second.publicKey)

        // What the app shows is what the browser got.
        val print = MessageDigest.getInstance("SHA-256").digest(second.encoded).joinToString(":") { "%02X".format(it) }
        waitFor("the new fingerprint in the app") {
            var shown = ""
            open().onActivity { shown = it.findViewById<TextView>(R.id.fingerprint).text.toString() }
            print in shown
        }
    }

    // The screen

    @Test fun theScreenIsWatchedInABrowser() {
        start()
        val page = page()
        page.watch()
        // The page connects again when a slow emulator takes too long for the first picture.
        val sessions = sessions()
        assertEquals("true", page.js("!document.getElementById('viewOnly').hidden"))
        assertEquals("true", page.js("document.getElementById('screenOff').hidden"))
        waitFor("sound", { page.received() }) { page.received().let { "audio" in it && "audio 0" !in it } }

        for (turned in listOf(UiAutomation.ROTATION_FREEZE_90, UiAutomation.ROTATION_FREEZE_0)) {
            val wide = !page.isWide()
            assertTrue(automation.setRotation(turned))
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

    @Test fun theScreenIsHeldAndNotTakenWhileNobodyWatches() {
        start()
        // Android takes a consent for five minutes only, so this cannot wait until someone watches.
        waitFor("the display, without a picture", { "$captured" }) { captured?.state == Display.STATE_OFF }
        val page = page()
        repeat(2) {
            page.watch()
            waitFor("the display to be on", { "$captured" }) { captured?.state == Display.STATE_ON }
            page.js("(location.reload(), 1)")
            waitFor("the end of the pictures", { "$captured" }) { captured?.state == Display.STATE_OFF }
        }
    }

    @Test fun aConsentThatIsNoLongerGoodEndsOnlyTheSharing() {
        val consent = consent()
        fun share() = context.startForegroundService(Intent(context, HostService::class.java).putExtra(HostService.CONSENT, consent))
        share()
        waitFor("the host", ::state) { "Ready at" in state() }
        share() // Android takes each only once.
        waitFor("the end of the sharing", ::state) { "no longer shared" in state() }
        val answer = ask("POST", "/api/offer", session(), body = JSONObject().put("sdp", offer("video")).put("fps", 60).toString())
        assertEquals(answer.text, listOf(409, "not-shared"), listOf(answer.status, answer.json.getString("code")))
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

    // Control

    @Test fun viewersOnlyWatchUntilTheUserAllowsMore() {
        fun status() = ask("GET", "/api/status", session()).json.getBoolean("viewOnly")
        start()
        val pad = beside(::Pad)
        val page = page()
        page.watch()
        for ((switch, service) in listOf(false to false, false to true, true to false)) {
            control(switch, service)
            assertTrue("switch $switch, service $service", status())
            page.finger("down", 0.75, 0.5)
            page.finger("up", 0.75, 0.5)
            SystemClock.sleep(500)
            assertEquals("switch $switch, service $service", "", pad.said)
        }
        control(switch = true, service = true)
        assertFalse(status())
        page.finger("down", 0.75, 0.5)
        waitFor("a touch", pad::said) { pad.said == "down 719,299" }
        assertTrue(state(), "can control" in state())

        control(switch = false, service = true)
        waitFor("the finger to go, without a press", pad::said) { pad.said == "down 719,299 cancel" }
        assertTrue(status())
        page.finger("up", 0.75, 0.5)
        page.finger("down", 0.75, 0.5)
        SystemClock.sleep(500)
        assertEquals("down 719,299 cancel", pad.said)
        assertEquals(listOf("control-on", "control-off"), log.readLines().map { it.split(' ')[1] }.filter { it.startsWith("control") }.takeLast(2))
    }

    @Test fun aViewerTouchesWhatItSees() {
        val pad = beside(::Pad)
        val page = controlling()
        fun tap(what: String) {
            waitFor("the picture to have the shape of the screen", { page.received() }) {
                val (wide, high) = page.js("[video.videoWidth, video.videoHeight].join()", "const video = document.querySelector('video');").trim('"').split(',').map(String::toInt)
                abs(wide.toDouble() / high - context.resources.displayMetrics.run { widthPixels.toDouble() / heightPixels }) < 0.02
            }
            SystemClock.sleep(1000) // The page takes a moment to lay itself out.
            pad.said = ""
            page.click(pad)
            waitFor("a tap $what", pad::said) { "click" in pad.events }
            assertEquals(pad.said, listOf("down", "up", "click"), pad.events.filter { it != "move" })
            for (spot in pad.places) assertNear(what, pad, spot)
        }
        tap("at first")
        SystemClock.sleep(500)

        waitFor("a double tap", pad::said) { // A slow emulator can take longer for one than Android allows.
            pad.said = ""
            repeat(2) { page.click(pad) }
            SystemClock.sleep(1000)
            "double" in pad.events && pad.events.last() == "click"
        }

        val (x, y) = middle(pad)
        pad.said = ""
        page.js("document.getElementById('stage').dispatchEvent(new WheelEvent('wheel', at($x, $y, { deltaY: 100 })))")
        waitFor("the end of the wheel", pad::said) { pad.events.lastOrNull() in listOf("cancel", "up", "click") }
        SystemClock.sleep(500)
        assertEquals("the wheel presses nothing", setOf("down", "move", "cancel"), pad.events.toSet() - "long") // On a slow emulator.

        pad.said = ""
        page.js("mouse('mousedown', $x, $y)")
        waitFor("a long press", pad::said) { "long" in pad.events }
        SystemClock.sleep(6000) // Longer than a viewer may be silent, but this one is there.
        assertEquals("the finger is still down", listOf("down", "long"), pad.events)
        page.js("mouse('mouseup', $x, $y)")
        waitFor("the end of it", pad::said) { pad.events.last() == "up" }

        pad.said = ""
        page.js("(mouse('mousedown', $x, $y), (async () => { for (let i = 1; i <= 60; i++) { await new Promise(requestAnimationFrame); mouse('mousemove', $x + i / 600, $y - i / 300); } mouse('mouseup', $x + 0.1, $y - 0.2); })(), 1)")
        waitFor("a drag", pad::said) { "up" in pad.events }
        assertEquals("one touch from beginning to end", setOf("move"), pad.events.drop(1).dropLast(1).toSet() - "long")
        val way = pad.places
        // Android guesses ahead where a finger will be when it draws, and can be a pixel or two off.
        assertTrue("${way.size} places: $way", way.size > 20 && way.zipWithNext().all { (a, b) -> b.x >= a.x - 3 && b.y <= a.y + 3 })
        assertTrue("$way", abs(way.last().x - way.first().x - 96) <= 3 && abs(way.first().y - way.last().y - 120) <= 3)

        for (turned in listOf(UiAutomation.ROTATION_FREEZE_90, UiAutomation.ROTATION_FREEZE_0)) {
            assertTrue(automation.setRotation(turned))
            waitFor("the device to turn") { context.resources.displayMetrics.run { widthPixels > heightPixels } == (turned == UiAutomation.ROTATION_FREEZE_0) }
            tap("after a turn")
        }
        try {
            shell("wm size 800x640")
            waitFor("another size") { context.resources.displayMetrics.widthPixels == 800 }
            tap("on another size")
        } finally {
            shell("wm size 960x600")
        }
        assertFalse("nothing of it is written down", Regex("[0-9]+,[0-9]+").containsMatchIn(log.readText()))
    }

    @Test fun theWheelMovesThePage() {
        lateinit var scroller: ScrollView
        beside { activity -> ScrollView(activity).apply { addView(View(activity).apply { minimumHeight = 5000 }) }.also { scroller = it } }
        val page = controlling()
        val (x, y) = middle(scroller)
        val density = context.resources.displayMetrics.density
        for ((by, expected) in listOf(200 to 200, 100 to 300, -250 to 50, 1500 to 1550)) { // The last one is higher than the screen.
            page.js("document.getElementById('stage').dispatchEvent(new WheelEvent('wheel', at($x, $y, { deltaY: $by })))")
            waitFor("the page at ${expected * density}", { "${scroller.scrollY}" }) { abs(scroller.scrollY - expected * density) <= 3 }
            SystemClock.sleep(500)
            assertEquals("as far as the wheel, and it does not fly on", expected * density, scroller.scrollY.toFloat(), 3f)
        }

        // A mouse that rests before the button is let go does not throw the page either.
        scroller.scrollTo(0, 1000)
        page.js("(mouse('mousedown', $x, $y), (async () => { for (let i = 1; i <= 10; i++) { await new Promise(requestAnimationFrame); mouse('mousemove', $x, $y - i / 60); } await new Promise((r) => setTimeout(r, 500)); mouse('mouseup', $x, $y - 1 / 6); })(), 1)")
        SystemClock.sleep(2500)
        assertTrue("${scroller.scrollY}", scroller.scrollY in 1085..1100) // Less what a finger moves before it is more than a tap.
    }

    @Test fun aViewerTypesAndGoesBack() {
        lateinit var fields: List<EditText>
        beside { activity ->
            fields = List(2) { EditText(activity).apply { inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE } }
            LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                fields.forEach { addView(it, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 100)) } // Above Android's keyboard.
            }
        }
        val field = fields[0]
        val page = controlling()
        fun text(text: String) = page.js("(field.value = '\\u200b$text', field.dispatchEvent(new InputEvent('input', { inputType: 'insertText', data: '$text' })))", "const field = document.getElementById('softKeyboard');")
        fun key(code: String, more: String = "") = page.js(
            "['keydown', 'keyup'].map((type) => document.getElementById('softKeyboard').dispatchEvent(new KeyboardEvent(type, { key: '$code'.replace(/^Key/, ''), code: '$code', bubbles: true, cancelable: true, $more })))",
        )
        fun expect(expected: String) = waitFor("\"$expected\"", { "\"${field.text}\"" }) { "${field.text}" == expected }

        text("lost") // There is no cursor yet.
        page.click(field)
        waitFor("a cursor") { InputService.running?.inputMethod?.currentInputConnection != null }
        text("한글 abc")
        expect("한글 abc")
        key("Backspace")
        key("ArrowLeft")
        text("👍")
        expect("한글 a👍b")
        key("Enter")
        expect("한글 a👍\nb")
        key("ArrowUp")
        key("Home")
        text("^")
        expect("^한글 a👍\nb")
        key("KeyA", "ctrlKey: true")
        text("끝")
        expect("끝")
        // A slow network brings a click and what was typed after it in one go.
        val (x, y) = middle(fields[1])
        waitFor("the text in the other field", { fields.joinToString { "${it.text}" } }) { // Again on an emulator that is too slow to move the cursor in time.
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                fields.zip(listOf("끝", "")).forEach { (field, text) -> field.setText(text) }
                fields[0].requestFocus()
            }
            SystemClock.sleep(500)
            page.js("(mouse('mousedown', $x, $y), mouse('mouseup', $x, $y), field.value = '\\u200bnext', field.dispatchEvent(new InputEvent('input', { inputType: 'insertText', data: 'next' })))", "const field = document.getElementById('softKeyboard');")
            SystemClock.sleep(1000)
            fields.map { "${it.text}" } == listOf("끝", "next")
        }
        assertFalse("nothing of it is written down", listOf("한글", "끝", "next").any { it in log.readText() })

        // The buttons of the device.
        val app = "${context.packageName}/${HostActivity::class.java.name}".replace("${context.packageName}/${context.packageName}", context.packageName)
        fun press(button: Int) = page.js("(document.querySelectorAll('#deviceKeys button')[$button].click(), 1)")
        fun isInFront() = "HostActivity" in inFront()
        fun isAway() = inFront().let { it.isNotEmpty() && "HostActivity" !in it }
        shell("am start -f 0x10008000 -a android.settings.SETTINGS") // Anew: Back would go through pages left open.
        waitFor("the settings", ::inFront) { isAway() }
        waitFor("the settings to take keys") { shell("dumpsys window").lines().any { "mCurrentFocus" in it && "settings" in it } } // Android drops a key that comes before.
        SystemClock.sleep(500)
        press(0)
        waitFor("the app again", ::inFront) { isInFront() }
        for (button in listOf(1, 2)) {
            SystemClock.sleep(1000)
            press(button)
            waitFor("another screen after button $button", ::inFront) { isAway() }
            shell("am start -n $app") // With -W it can wait without end.
            waitFor("the app: $app", ::inFront) { isInFront() }
        }
        SystemClock.sleep(2000) // Closing an activity that still comes back waits in vain.
    }

    @Test fun theEndOfASessionTakesTheFingerAway() {
        val pad = beside(::Pad)
        val page = controlling()
        val ends = listOf<Pair<String, () -> Unit>>(
            "replaced" to {
                assertEquals(200, ask("POST", "/api/offer", session(), body = JSONObject().put("sdp", offer("video")).put("fps", 60).toString()).status)
            },
            "disconnected" to { page.js("(document.getElementById('logout').click(), 1)") },
            "sign-in ended" to {
                HostSettings(context).password = Native.hashPassword("another password".toByteArray())
                HostService.running!!.passwordChanged()
            },
        )
        for ((reason, end) in ends) {
            waitFor("control") { page.js("document.getElementById('deviceKeys').hidden") == "false" }
            pad.said = ""
            page.finger("down", 0.75, 0.5)
            waitFor("a touch", pad::said) { "down" in pad.events }
            end()
            waitFor("the end: $reason", { log.readLines().takeLast(3).toString() }) { log.readLines().last { "session-end" in it && "never connected" !in it }.replace("\"", "").endsWith("reason=$reason") }
            waitFor("the finger to go", pad::said) { pad.events - "long" == listOf("down", "cancel") }
            runCatching { page.finger("up", 0.75, 0.5); page.finger("down", 0.75, 0.5) }
            SystemClock.sleep(500)
            assertEquals(listOf("down", "cancel"), pad.events - "long")
            if (reason != "sign-in ended") {
                page.js("(location.reload(), 1)")
                SystemClock.sleep(1000)
                page.watch()
            }
        }
    }

    @Test fun aSignInThatEndedTouchesNothing() {
        val pad = beside(::Pad)
        val page = controlling()
        Password.replace(hash) // Without a word to the session, which finds out within a second.
        repeat(5) {
            page.finger("down", 0.75, 0.5)
            page.finger("up", 0.75, 0.5)
        }
        waitFor("the end of the session") { "session-end" in log.readLines().last() }
        SystemClock.sleep(500)
        assertEquals("", pad.said)
    }

    // What the app itself shows

    @Test fun whoWatchesSeesThisAppUnlessAPasswordIsTyped() {
        start()
        // Android blacks out a window with a field for a password while the screen is shared.
        fun hidden() = context.packageName in shell("dumpsys window").substringAfter("Packages that should block screen capture", "").substringBefore("ScreenRecordingCallbackController")
        for (typing in listOf(false, true, false)) {
            waitFor("the window to be hidden: $typing") { hidden() == typing }
            SystemClock.sleep(1000)
            assertEquals(typing, hidden())
            open().onActivity { it.findViewById<Button>(R.id.change_password).performClick() }
        }
    }

    @Test fun theAppSaysWhatControlNeeds() {
        fun shown(): List<Any> {
            lateinit var all: List<Any>
            open().onActivity {
                all = listOf(it.findViewById<Switch>(R.id.control).isChecked, it.findViewById<TextView>(R.id.control_note).text, it.findViewById<View>(R.id.control_settings).isShown)
            }
            return all
        }
        // Nobody has touched the switch, as after an update of an app that had none.
        context.getSharedPreferences("host", Context.MODE_PRIVATE).edit().remove("control").commit()
        assertEquals(listOf(false, context.getString(R.string.control_off), false), shown())
        control(switch = true, service = false)
        assertEquals(listOf(true, context.getString(R.string.control_lacks), true), shown())
        control(switch = true, service = true)
        assertEquals(listOf(true, context.getString(R.string.control_on), false), shown())
        control(switch = true, service = false)
        assertEquals(listOf(true, context.getString(R.string.control_lacks), true), shown())
    }

    @Test fun theAppSaysThatAPasswordWasSaved() {
        HostSettings(context).password = null
        val said = mutableListOf<Any>()
        fun look() = open().onActivity { activity ->
            said.clear()
            for (id in listOf(R.id.password, R.id.change_password)) said += activity.findViewById<View>(id).isShown
            said += activity.findViewById<TextView>(R.id.message).text.toString()
        }
        look()
        assertEquals("the field is there when there is no password yet", listOf(true, false, ""), said)
        open().onActivity {
            it.findViewById<EditText>(R.id.password).setText("a new password")
            it.findViewById<Button>(R.id.save).performClick()
        }
        waitFor("the word that it was saved", { "$said" }) { look(); said == listOf(false, true, context.getString(R.string.saved_password)) }
        start()
        assertEquals(200, signIn("a new password").status)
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

    /** What Android puts the pictures of the screen on. It is off when there is nowhere to put them. */
    private val captured get() = context.getSystemService(DisplayManager::class.java).displays.find { it.name == "CokacRemote" }

    /** The consent to share the screen, before the app has used it. */
    private fun consent(): Intent {
        val asker = Asker()
        @Suppress("DEPRECATION")
        open().onActivity {
            it.fragmentManager.beginTransaction().add(asker, null).commitNow()
            asker.startActivityForResult(it.getSystemService(MediaProjectionManager::class.java).createScreenCaptureIntent(), 1)
        }
        waitFor("the consent") { asker.answer != null }
        return asker.answer!!
    }

    private fun press(id: String): Boolean {
        val root: AccessibilityNodeInfo = automation.rootInActiveWindow ?: return false
        return root.findAccessibilityNodeInfosByViewId(id).firstOrNull { it.isEnabled }?.performAction(AccessibilityNodeInfo.ACTION_CLICK) ?: false
    }

    private fun answers(address: String) = try {
        Socket().use { it.connect(InetSocketAddress(address, PORT), 2000) }
        true
    } catch (_: IOException) {
        false
    }

    private class Reply(val status: Int, val headers: Map<String, String>, val text: String) {
        val json get() = JSONObject(text)
    }

    private fun connect(): SSLSocket = (trusting.socketFactory.createSocket() as SSLSocket).apply {
        soTimeout = 20_000
        connect(InetSocketAddress(TestVpn.V4, PORT), 5000)
        startHandshake()
    }

    private fun certificate() = connect().use { it.session.peerCertificates.single() as X509Certificate }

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

    /** Switches control on or off, in the app and in Android's settings. */
    private fun control(switch: Boolean, service: Boolean) {
        if ((InputService.running != null) != service) {
            // Android does not start a service again that ended with its app, unless it was switched off before.
            shell("settings put secure enabled_accessibility_services ''")
            if (service) shell("settings put secure enabled_accessibility_services ${context.packageName}/${InputService::class.java.name}")
            waitFor("the service: $service") { (InputService.running != null) == service }
        }
        open().onActivity { activity -> activity.findViewById<Switch>(R.id.control).run { if (isChecked != switch) performClick() } }
        SystemClock.sleep(200)
    }

    /** Writes down what touches it. */
    private class Pad(context: Context) : View(context) {
        @Volatile var said = ""
        private val twice = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDoubleTap(event: MotionEvent) = true.also { say("double") }
        })

        init {
            setOnClickListener { say("click") }
            setOnLongClickListener { true.also { say("long") } }
        }

        private fun say(what: String) { said = "$said $what".trim() }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(event: MotionEvent): Boolean {
            say(listOf("down", "up", "move", "cancel")[event.actionMasked] + if (event.actionMasked == 3) "" else " ${event.rawX.toInt()},${event.rawY.toInt()}")
            twice.onTouchEvent(event)
            return super.onTouchEvent(event)
        }

        /** Without the places. */
        val events get() = said.split(' ').filter { it.all(Char::isLetter) }
        val places get() = Regex("""(\d+),(\d+)""").findAll(said).map { Spot(it.groupValues[1].toInt(), it.groupValues[2].toInt()) }.toList()
    }

    /** Puts a view at the right half of the screen, for a page at the left. */
    private fun <T : View> beside(make: (HostActivity) -> T): T {
        lateinit var view: T
        open().onActivity { activity ->
            halves = LinearLayout(activity)
            activity.addContentView(halves, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            view = make(activity)
            halves!!.addView(view, half)
        }
        return view
    }

    private var halves: LinearLayout? = null
    private val half get() = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)

    /** A page that controls the device, with something at its side to do that to. */
    private fun controlling(): WebView {
        start()
        val page = page()
        page.watch()
        control(switch = true, service = true)
        waitFor("the page to take control") { page.js("document.getElementById('deviceKeys').hidden") == "false" }
        page.js("""(window.at = (x, y, more) => {
            const video = document.querySelector('video'), box = video.getBoundingClientRect();
            const scale = Math.min(box.width / video.videoWidth, box.height / video.videoHeight);
            return { bubbles: true, cancelable: true, button: 0, ...more,
                clientX: box.left + box.width / 2 + (x - 0.5) * video.videoWidth * scale, clientY: box.top + box.height / 2 + (y - 0.5) * video.videoHeight * scale };
        }, window.mouse = (type, x, y) => (type === 'mousedown' ? document.getElementById('stage') : window).dispatchEvent(new MouseEvent(type, at(x, y, { buttons: type === 'mouseup' ? 0 : 1 }))), 1)""")
        return page
    }

    /** Asked from here, a view can answer with the place of another one that Android is just working out. */
    private fun place(view: View) = IntArray(2).also { InstrumentationRegistry.getInstrumentation().runOnMainSync { view.getLocationOnScreen(it) } }

    /** The middle of a view, as a share of the screen. */
    private fun middle(view: View): Pair<Double, Double> {
        val at = place(view)
        @Suppress("DEPRECATION")
        val screen = context.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY).run { Point().also(::getRealSize) }
        return Pair((at[0] + view.width / 2.0) / screen.x, (at[1] + view.height / 2.0) / screen.y)
    }

    private fun WebView.click(view: View) = middle(view).let { (x, y) -> js("(mouse('mousedown', $x, $y), mouse('mouseup', $x, $y), 1)") }

    /** One pixel of the page is more than one of the screen here. */
    private fun assertNear(what: String, view: View, spot: Spot) {
        val at = place(view)
        assertTrue("$what: $spot", abs(at[0] + view.width / 2 - spot.x) <= 2 && abs(at[1] + view.height / 2 - spot.y) <= 2)
    }

    private fun inFront() = shell("dumpsys activity activities").lines().find { "topResumedActivity" in it }.orEmpty()

    /** Sends to the host what the page would, whether or not the page would do it now. */
    private fun WebView.send(message: ByteArray) = js("(window.input.send(new Uint8Array(${message.map { it.toInt() and 0xff }})), 1)")

    private fun WebView.finger(what: String, x: Double, y: Double) {
        val order = ++order
        val kind = listOf("move", "down", "up").indexOf(what) + 1
        val message = ByteBuffer.allocate(11).order(ByteOrder.LITTLE_ENDIAN).put(kind.toByte()).put(0)
        if (kind > 1) message.put(0)
        message.putShort((x * 65535).toInt().toShort()).putShort((y * 65535).toInt().toShort()).putInt(order)
        send(message.array().copyOf(message.position()))
    }

    private var order = 1000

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
                halves?.addView(this, 0, half)
                    ?: activity.addContentView(this, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                loadUrl("https://${TestVpn.V4}:$PORT/")
            }
        }
        waitFor("the page") { view.js("document.readyState") == "\"complete\"" }
        return view
    }

    /** Signs in and waits for the screen. */
    private fun WebView.watch() {
        waitFor("the password form", { js("document.getElementById('connectionTitle').textContent") }) {
            js("!!document.getElementById('passwordForm') && !document.getElementById('passwordForm').hidden") == "true"
        }
        js("(window.RTCPeerConnection = class extends RTCPeerConnection { constructor(...a) { super(...a); window.pc = this; } " +
            "createDataChannel(...a) { const channel = super.createDataChannel(...a); if (a[0] === 'input') window.input = channel; return channel; } }, 1)")
        js("document.getElementById('passwordInput').value = '$PASSWORD'")
        js("document.getElementById('passwordForm').requestSubmit()")
        waitFor("a picture that moves", { js(ABOUT) + "\n" + received() + "\n" + log.readLines().takeLast(5) }) { frames() > 5 }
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
        private const val ABOUT = "JSON.stringify({title: document.getElementById('connectionTitle').textContent, detail: document.getElementById('connectionSub')?.textContent, " +
            "codecs: RTCRtpReceiver.getCapabilities('video').codecs.map((c) => c.mimeType + ' ' + (c.sdpFmtpLine || ''))})"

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

        /** Without the flag Android stops every accessibility service while a test runs, and with it the one of this app. */
        private val automation: UiAutomation
            get() = InstrumentationRegistry.getInstrumentation().getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)

        private fun shell(command: String): String = ParcelFileDescriptor.AutoCloseInputStream(
            automation.executeShellCommand(command),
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
            automation.setRotation(UiAutomation.ROTATION_UNFREEZE)
            shell("wm size reset")
            shell("wm density reset")
        }
    }
}
