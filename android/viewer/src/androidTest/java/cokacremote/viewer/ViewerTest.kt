package cokacremote.viewer

import android.app.UiAutomation
import android.content.ClipData
import android.content.ClipboardManager
import android.content.DialogInterface
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.MediaStore
import android.view.InputDevice
import android.view.KeyEvent
import android.view.View
import android.widget.EditText
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class ViewerTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext
    private lateinit var host: TestHost
    private lateinit var scenario: ActivityScenario<MainActivity>

    @Before fun start() {
        host = TestHost(instrumentation.context.assets)
        scenario = ActivityScenario.launch(MainActivity::class.java)
    }

    @After fun stop() {
        scenario.close()
        host.close()
    }

    private fun <T> onActivity(run: (MainActivity) -> T): T {
        var result: Result<T>? = null
        scenario.onActivity { result = runCatching { run(it) } }
        return result!!.getOrThrow()
    }

    private fun waitUntil(what: String, condition: () -> Boolean) {
        val end = SystemClock.uptimeMillis() + 30_000
        while (!condition()) {
            assertTrue("Timed out: $what", SystemClock.uptimeMillis() < end)
            SystemClock.sleep(100)
        }
    }

    /** The value of an expression in the page, as JSON. */
    private fun js(expression: String): String {
        val done = CountDownLatch(1)
        var value = ""
        onActivity { it.page!!.evaluateJavascript(expression) { answer -> value = answer; done.countDown() } }
        assertTrue("No answer: $expression", done.await(30, TimeUnit.SECONDS))
        return value
    }

    private fun waitForPage(expression: String, expected: String = "true") {
        var last = ""
        val end = SystemClock.uptimeMillis() + 30_000
        while (SystemClock.uptimeMillis() < end) {
            last = js(expression)
            if (last == expected) return
            SystemClock.sleep(100)
        }
        assertEquals(expression, expected, last)
    }

    private fun openKeyPage(platform: String, desktop: Boolean = true) {
        host.platform = platform
        onActivity { it.connect(host.url + "keys.html", desktop) }
        waitForPage("window.ready === true")
        waitUntil("the app knows the state of the page") {
            onActivity { it.findViewById<View>(R.id.page_container).keepScreenOn && it.page?.platform == platform }
        }
    }

    private fun key(action: Int, code: Int, scanCode: Int, meta: Int = 0) = onActivity {
        val now = SystemClock.uptimeMillis()
        it.dispatchKeyEvent(KeyEvent(now, now, action, code, 0, meta, 1, scanCode, 0, InputDevice.SOURCE_KEYBOARD))
    }

    private fun press(code: Int, scanCode: Int, meta: Int = 0) {
        key(KeyEvent.ACTION_DOWN, code, scanCode, meta)
        key(KeyEvent.ACTION_UP, code, scanCode, meta)
    }

    /** Runs a shell command and waits for it to end. */
    private fun shell(command: String) {
        ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command)).use { it.readBytes() }
    }

    // Keys

    @Test fun aKeyReachesTheHostOnce() {
        openKeyPage("macos")
        press(KeyEvent.KEYCODE_A, 30)
        waitForPage("keys()", "\"down KeyA 0, up KeyA 0\"")
    }

    @Test fun metaTabReachesTheHost() {
        openKeyPage("macos")
        val meta = KeyEvent.META_META_ON or KeyEvent.META_META_LEFT_ON
        key(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_META_LEFT, 125, meta)
        press(KeyEvent.KEYCODE_TAB, 15, meta)
        key(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_META_LEFT, 125)
        waitForPage("keys()", "\"down MetaLeft 8, down Tab 8, up Tab 8, up MetaLeft 0\"")
    }

    @Test fun theKoreanEnglishKeyIsCapsLockForAMac() {
        openKeyPage("macos")
        press(KeyEvent.KEYCODE_LANGUAGE_SWITCH, 368)
        waitForPage("wire.map((e) => e.action + e.code).join()", "\"downCapsLock,upCapsLock\"")
    }

    @Test fun theKoreanEnglishKeyIsItselfForWindows() {
        openKeyPage("windows")
        press(KeyEvent.KEYCODE_LANGUAGE_SWITCH, 368)
        waitForPage("wire.map((e) => e.action + e.code).join()", "\"downLang1,upLang1\"")
    }

    @Test fun aHeldKeyIsLetGoWhenAnotherWindowComesInFront() {
        openKeyPage("macos")
        key(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A, 30)
        waitForPage("keys()", "\"down KeyA 0\"")
        shell("cmd statusbar expand-notifications")
        try {
            waitUntil("the app is no longer in front") { !onActivity { it.hasWindowFocus() } }
            waitForPage("keys()", "\"down KeyA 0, up KeyA 0\"")
        } finally {
            shell("cmd statusbar collapse")
        }
    }

    // The host's real page

    @Test fun theDesktopLayoutOpensAndAsksForThePassword() {
        onActivity { it.connect(host.url, desktop = true) }
        waitForPage("document.getElementById('passwordForm')?.hidden === false")
        assertEquals("false", js("document.body.classList.contains('touch-mode')"))
        assertEquals("false", js("/Android/.test(navigator.userAgent)"))
        assertEquals("the sign-in is not the remote screen", false, onActivity { it.findViewById<View>(R.id.page_container).keepScreenOn })
    }

    @Test fun theTouchLayoutStaysAsInTheBrowser() {
        onActivity { it.connect(host.url, desktop = false) }
        waitForPage("document.getElementById('passwordForm')?.hidden === false")
        assertEquals("true", js("document.body.classList.contains('touch-mode')"))
    }

    // Clipboard and files

    @Test fun textIsCopiedBothWays() {
        openKeyPage("macos")
        val clipboard = app.getSystemService(ClipboardManager::class.java)
        js("navigator.clipboard.writeText('호스트에서')")
        waitUntil("text from the page is on the clipboard") {
            onActivity { clipboard.primaryClip?.getItemAt(0)?.text?.toString() } == "호스트에서"
        }
        onActivity { clipboard.setPrimaryClip(ClipData.newPlainText(null, "태블릿에서")) }
        js("navigator.clipboard.readText().then((text) => { window.read = text; }), 0")
        waitForPage("window.read", "\"태블릿에서\"")
    }

    @Test fun aFileOfTheHostIsSavedWithItsName() {
        val downloads = MediaStore.Downloads.EXTERNAL_CONTENT_URI
        app.contentResolver.delete(downloads, null, null)
        openKeyPage("macos")
        js("document.getElementById('download').click()")
        var saved: Pair<String, String>? = null
        waitUntil("the file is in Downloads") {
            val columns = arrayOf(MediaStore.Downloads.DISPLAY_NAME, MediaStore.Downloads._ID)
            app.contentResolver.query(downloads, columns, null, null, null)?.use { rows ->
                if (rows.moveToFirst()) {
                    val file = downloads.buildUpon().appendPath(rows.getString(1)).build()
                    saved = rows.getString(0) to app.contentResolver.openInputStream(file)!!.use { it.reader().readText() }
                }
            }
            saved != null
        }
        assertEquals("시험.txt" to TestHost.FILE, saved)
    }

    // The app around the page

    @Test fun aHostThatDoesNotAnswerLeadsBackToTheAddressWithTheReason() {
        onActivity { it.connect("https://127.0.0.1:9/", desktop = true) }
        waitUntil("the address form is back") { onActivity { it.page } == null }
        onActivity {
            assertEquals(View.VISIBLE, it.findViewById<View>(R.id.form).visibility)
            assertEquals(View.VISIBLE, it.findViewById<View>(R.id.message).visibility)
            assertTrue(it.findViewById<TextView>(R.id.message).text.contains("ERR_"))
        }
    }

    @Test fun aPlainHttpAddressIsNotOpened() = onActivity {
        it.findViewById<EditText>(R.id.address).setText("http://my-mac.tail1.ts.net")
        it.submit()
        assertNull(it.page)
        assertEquals(it.getString(R.string.error_address), it.findViewById<TextView>(R.id.message).text)
    }

    @Test fun aLinkThatLeavesTheHostDoesNotReplaceTheSession() {
        openKeyPage("macos")
        js("location.href = 'cokacremote-test://elsewhere'")
        SystemClock.sleep(1_000)
        assertEquals("true", js("window.ready"))
    }

    @Test fun turningTheTabletKeepsTheSession() {
        openKeyPage("macos")
        val before = onActivity { it.page }
        val orientation = onActivity { it.resources.configuration.orientation }
        instrumentation.uiAutomation.setRotation(UiAutomation.ROTATION_FREEZE_90)
        try {
            waitUntil("the tablet is turned") { onActivity { it.resources.configuration.orientation } != orientation }
            assertSame(before, onActivity { it.page })
            assertEquals("true", js("window.ready"))
        } finally {
            instrumentation.uiAutomation.setRotation(UiAutomation.ROTATION_FREEZE_0)
        }
    }

    @Test fun backAsksBeforeTheSessionEnds() {
        openKeyPage("macos")
        shell("input keyevent KEYCODE_BACK")
        waitUntil("the question is shown") { onActivity { it.leaveDialog?.isShowing } == true }
        assertNotNull(onActivity { it.page })
        onActivity { it.leaveDialog!!.getButton(DialogInterface.BUTTON_POSITIVE).performClick() }
        waitUntil("the address form is back") { onActivity { it.page } == null }
    }
}
