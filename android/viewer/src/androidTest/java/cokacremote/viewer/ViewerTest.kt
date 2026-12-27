package cokacremote.viewer

import android.Manifest
import android.app.UiAutomation
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.DialogInterface
import android.content.pm.PackageManager
import android.graphics.Insets
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.MediaStore
import android.view.Display
import android.view.InputDevice
import android.view.KeyEvent
import android.view.View
import android.view.WindowInsets
import android.view.accessibility.AccessibilityEvent
import android.widget.EditText
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Locale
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
        // Android explains full screen once, in a window that takes the keys until it is confirmed.
        shell("settings put secure immersive_mode_confirmations confirmed")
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
            if (SystemClock.uptimeMillis() > end) {
                val front = shell("dumpsys window displays").lines().filter { "mCurrentFocus" in it }
                throw AssertionError("Timed out: $what. In front: $front")
            }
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

    private fun openKeyPage(platform: String, desktop: Boolean = true, koreanEnglishKey: Boolean = false) {
        host.platform = platform
        host.koreanEnglishKey = koreanEnglishKey
        onActivity { it.connect(host.url + "keys.html", desktop) }
        waitForPage("window.ready === true")
        waitUntil("the app knows the state of the page") {
            remoteIsInFront() && onActivity { it.page?.platform } == platform
        }
        waitUntil("keys go to the app") { onActivity { it.hasWindowFocus() } }
    }

    private fun remoteIsInFront(): Boolean = onActivity { it.findViewById<View>(R.id.page_container).keepScreenOn }

    /** A key on its way through the system, which takes its own shortcuts first. */
    private fun key(action: Int, code: Int, scanCode: Int, meta: Int = 0) {
        val now = SystemClock.uptimeMillis()
        val event = KeyEvent(now, now, action, code, 0, meta, 1, scanCode, 0, InputDevice.SOURCE_KEYBOARD)
        instrumentation.uiAutomation.injectInputEvent(event, true)
    }

    /** A key together with one that is held. */
    private fun pressWith(modifier: Int, modifierScanCode: Int, meta: Int, code: Int, scanCode: Int) {
        key(KeyEvent.ACTION_DOWN, modifier, modifierScanCode, meta)
        press(code, scanCode, meta)
        key(KeyEvent.ACTION_UP, modifier, modifierScanCode)
    }

    private fun pressCommand(code: Int, scanCode: Int) =
        pressWith(KeyEvent.KEYCODE_META_LEFT, 125, KeyEvent.META_META_ON or KeyEvent.META_META_LEFT_ON, code, scanCode)

    private fun pressControl(code: Int, scanCode: Int) =
        pressWith(KeyEvent.KEYCODE_CTRL_LEFT, 29, KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON, code, scanCode)

    /** Runs [check] as on a tablet with this language. */
    private fun inLanguage(language: Locale, check: () -> Unit) {
        val before = Locale.getDefault()
        Locale.setDefault(language)
        try {
            check()
        } finally {
            Locale.setDefault(before)
        }
    }

    private fun assumeKeysCanBeCaptured() =
        assumeTrue("Android 16 QPR2 or later", Build.VERSION.SDK_INT_FULL >= Build.VERSION_CODES_FULL.BAKLAVA_1)

    private fun press(code: Int, scanCode: Int, meta: Int = 0) {
        key(KeyEvent.ACTION_DOWN, code, scanCode, meta)
        key(KeyEvent.ACTION_UP, code, scanCode, meta)
    }

    /** Runs a shell command, waits for it to end and returns what it printed. */
    private fun shell(command: String): String =
        ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command))
            .use { it.readBytes().decodeToString() }

    /** Turns the tablet for the time of [check]. */
    private fun whileTurned(check: () -> Unit) {
        val orientation = onActivity { it.resources.configuration.orientation }
        instrumentation.uiAutomation.setRotation(UiAutomation.ROTATION_FREEZE_90)
        try {
            waitUntil("the tablet is turned") { onActivity { it.resources.configuration.orientation } != orientation }
            check()
        } finally {
            instrumentation.uiAutomation.setRotation(UiAutomation.ROTATION_FREEZE_0)
        }
    }

    private fun addressHasRoom(): Boolean = onActivity { activity ->
        activity.findViewById<View>(R.id.address).run { isShown && width > rootView.width / 2 }
    }

    // Keys

    @Test fun aKeyReachesTheHostOnce() {
        openKeyPage("macos")
        press(KeyEvent.KEYCODE_A, 30)
        waitForPage("keys()", "\"down KeyA 0, up KeyA 0\"")
    }

    @Test fun metaTabReachesTheHost() {
        assumeKeysCanBeCaptured()
        openKeyPage("macos")
        val meta = KeyEvent.META_META_ON or KeyEvent.META_META_LEFT_ON
        key(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_META_LEFT, 125, meta)
        press(KeyEvent.KEYCODE_TAB, 15, meta)
        key(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_META_LEFT, 125)
        waitForPage("keys()", "\"down MetaLeft 8, down Tab 8, up Tab 8, up MetaLeft 0\"")
    }

    @Test fun systemShortcutsAreCapturedOnlyWhileTheRemoteScreenIsInFront() {
        assumeKeysCanBeCaptured()
        fun captured() = onActivity { it.window.attributes.hasKeyboardCapture() }
        assertEquals(PackageManager.PERMISSION_GRANTED, app.checkSelfPermission(Manifest.permission.CAPTURE_KEYBOARD))
        assertFalse(captured())
        openKeyPage("macos")
        assertTrue(captured())
        js("document.getElementById('connection').hidden = false")
        waitUntil("the remote screen is covered") { !remoteIsInFront() }
        assertFalse(captured())
    }

    @Test fun theKoreanEnglishKeyReachesAMac() {
        openKeyPage("macos", koreanEnglishKey = true)
        press(KeyEvent.KEYCODE_KANA, 122)
        waitForPage("keys()", "\"down Lang1 0, up Lang1 0\"")
    }

    @Test fun aMacWithoutKoreanGetsCapsLockForTheKoreanEnglishKey() {
        openKeyPage("macos")
        press(KeyEvent.KEYCODE_KANA, 122)
        waitForPage("wire.map((e) => e.action + e.code).join()", "\"downCapsLock,upCapsLock\"")
    }

    @Test fun theRightAltOfAKoreanTabletIsTheKoreanEnglishKeyOfAMac() = inLanguage(Locale.KOREAN) {
        openKeyPage("macos", koreanEnglishKey = true)
        key(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ALT_RIGHT, 100, RIGHT_ALT)
        // Typed before that key is up again, and still not with Option.
        press(KeyEvent.KEYCODE_A, 30, RIGHT_ALT)
        key(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ALT_RIGHT, 100)
        waitForPage("keys()", "\"down Lang1 0, down KeyA 0, up KeyA 0, up Lang1 0\"")
    }

    @Test fun theRightAltStaysItselfForOtherHostsAndOnOtherTablets() {
        fun check(language: Locale, platform: String, koreanEnglishKey: Boolean) = inLanguage(language) {
            openKeyPage(platform, koreanEnglishKey = koreanEnglishKey)
            press(KeyEvent.KEYCODE_ALT_RIGHT, 100, RIGHT_ALT)
            waitForPage("keys()", "\"down AltRight 4, up AltRight 0\"")
        }
        check(Locale.KOREAN, "windows", koreanEnglishKey = false)
        check(Locale.KOREAN, "macos", koreanEnglishKey = false)
        check(Locale.ENGLISH, "macos", koreanEnglishKey = true)
    }

    @Test fun theTabletsKeyboardAppDoesNotGetTheKeysThatSwitchItsLanguage() = inLanguage(Locale.KOREAN) {
        val keys = listOf(KeyEvent.KEYCODE_LANGUAGE_SWITCH, KeyEvent.KEYCODE_KANA, KeyEvent.KEYCODE_ALT_RIGHT)
        fun keptFromIt() = (keys + KeyEvent.KEYCODE_A).filter { code ->
            onActivity { it.page!!.dispatchKeyEventPreIme(KeyEvent(KeyEvent.ACTION_DOWN, code)) }
        }
        openKeyPage("macos", koreanEnglishKey = true)
        assertEquals(keys, keptFromIt())
        openKeyPage("macos")
        assertEquals("the right Alt is Option there", keys - KeyEvent.KEYCODE_ALT_RIGHT, keptFromIt())
        // In the touch layout text is typed with that app.
        openKeyPage("macos", desktop = false, koreanEnglishKey = true)
        assertEquals(emptyList<Int>(), keptFromIt())
    }

    @Test fun theKeyThatSwitchesTheLanguageOfTheTabletIsCapturedToo() {
        assumeKeysCanBeCaptured()
        openKeyPage("macos", koreanEnglishKey = true)
        press(KeyEvent.KEYCODE_LANGUAGE_SWITCH, 368)
        waitForPage("keys()", "\"down Lang1 0, up Lang1 0\"")
    }

    @Test fun theKoreanEnglishKeyIsItselfForWindows() {
        openKeyPage("windows")
        press(KeyEvent.KEYCODE_KANA, 122)
        waitForPage("wire.map((e) => e.action + e.code).join()", "\"downLang1,upLang1\"")
    }

    @Test fun aHeldKeyIsLetGoWhenAnotherWindowComesInFront() {
        openKeyPage("macos")
        key(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A, 30)
        waitForPage("wire.at(-1)?.action", "\"down\"")
        shell("cmd statusbar expand-notifications")
        try {
            waitForPage("wire.at(-1).action", "\"up\"")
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
        assertFalse("the sign-in is not the remote screen", remoteIsInFront())
    }

    @Test fun theRealPageTellsWhatTheAppNeedsToKnow() {
        onActivity { it.connect(host.url, desktop = true) }
        waitForPage("document.getElementById('passwordForm')?.hidden === false")
        host.platform = "windows"
        js("import(location.origin + '/api.js').then(({ api }) => api('/api/status')), 0")
        js("document.getElementById('connection').hidden = true")
        waitUntil("the remote screen is in front") { remoteIsInFront() }
        waitUntil("the kind of host is known") { onActivity { it.page?.platform } == "windows" }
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

    private var copied: String?
        get() = onActivity { app.getSystemService(ClipboardManager::class.java).primaryClip?.getItemAt(0)?.text?.toString() }
        set(text) = onActivity { app.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText(null, text)) }

    /** The user goes to an app on another screen, or comes back. The window keeps its focus on some tablets. */
    private fun goToAnotherScreen(gone: Boolean) = onActivity { it.onTopResumedActivityChanged(!gone) }

    @Test fun textCopiedOnTheTabletIsPastedOnTheHost() {
        assumeKeysCanBeCaptured()
        openKeyPage("macos")
        copied = "하나"
        pressCommand(KeyEvent.KEYCODE_V, 47)
        waitForPage("posted.join()", "\"하나\"")
        copied = "둘"
        pressControl(KeyEvent.KEYCODE_V, 47)
        waitForPage("posted.join()", "\"하나,둘\"")
        waitForPage("wire.filter((e) => e.code === 'KeyV' && e.action === 'down').length", "2")
    }

    @Test fun textCopiedOnAnotherScreenIsPastedOnTheHost() {
        assumeKeysCanBeCaptured()
        openKeyPage("macos")
        // From here on the host's clipboard counts, until the user copies somewhere else.
        pressCommand(KeyEvent.KEYCODE_C, 46)
        waitForPage("wire.some((e) => e.code === 'KeyC' && e.action === 'up')")
        goToAnotherScreen(true)
        copied = "다른 화면에서"
        goToAnotherScreen(false)
        pressCommand(KeyEvent.KEYCODE_V, 47)
        waitForPage("posted.join()", "\"다른 화면에서\"")
    }

    @Test fun theClipboardIsLeftAloneWhileTheUserIsOnAnotherScreen() {
        openKeyPage("macos")
        goToAnotherScreen(true)
        copied = "태블릿에서"
        js("fromHost({ type: 'clipboard-text', text: '호스트에서' }), 0")
        waitForPage("offered.length", "1")
        assertEquals("태블릿에서", copied)
        for (request in listOf("readText()", "writeText('호스트에서')")) {
            js("window.answer = null; navigator.clipboard.$request.then(() => { answer = 'done'; }, (error) => { answer = error.name; }), 0")
            waitForPage("window.answer", "\"NotAllowedError\"")
        }
        assertEquals("태블릿에서", copied)

        goToAnotherScreen(false)
        js("fromHost({ type: 'clipboard-text', text: '호스트에서' }), 0")
        waitUntil("text from the host is on the clipboard") { copied == "호스트에서" }
    }

    @Test fun aHeldKeyIsLetGoWhenTheUserGoesToAnotherScreen() {
        openKeyPage("macos")
        key(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A, 30)
        waitForPage("wire.at(-1)?.action", "\"down\"")
        goToAnotherScreen(true)
        waitForPage("wire.at(-1).action", "\"up\"")
    }

    @Test fun theClipboardStaysOnTheTabletWhileTheRemoteScreenIsNotInFront() {
        openKeyPage("macos")
        onActivity { app.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText(null, "secret")) }
        js("document.getElementById('connection').hidden = false")
        waitUntil("the remote screen is covered") { !remoteIsInFront() }
        js("navigator.clipboard.readText().then((text) => { window.read = text; }, (error) => { window.read = error.name; }), 0")
        waitForPage("window.read", "\"NotAllowedError\"")
    }

    @Test fun aFileOfTheHostIsSavedWithItsName() {
        deleteTestFiles()
        openKeyPage("macos")
        js("document.getElementById('download').click()")
        var saved: Pair<String, String>? = null
        waitUntil("the file is in Downloads") {
            val columns = arrayOf(MediaStore.Downloads.DISPLAY_NAME, MediaStore.Downloads._ID)
            app.contentResolver.query(downloads, columns, TEST_FILES, null, null)?.use { rows ->
                if (rows.moveToFirst()) {
                    val file = downloads.buildUpon().appendPath(rows.getString(1)).build()
                    saved = rows.getString(0) to app.contentResolver.openInputStream(file)!!.use { it.reader().readText() }
                }
            }
            saved != null
        }
        assertEquals("시험.txt" to TestHost.FILE, saved)
        deleteTestFiles()
    }

    @Test fun aFileThatCannotBeSavedDoesNotEndTheSession() {
        deleteTestFiles()
        val name = ContentValues().apply { put(MediaStore.Downloads.DISPLAY_NAME, "시험.txt") }
        // The media store numbers files of the same name, up to a limit.
        val full = (1..100).any {
            runCatching { app.contentResolver.run { openOutputStream(insert(downloads, name)!!)!!.close() } }.isFailure
        }
        val handler = Thread.getDefaultUncaughtExceptionHandler()
        var crash: Throwable? = null
        Thread.setDefaultUncaughtExceptionHandler { _, error -> crash = error }
        try {
            assertTrue("the media store has no limit any more", full)
            openKeyPage("macos")
            js("document.getElementById('download').click()")
            SystemClock.sleep(3_000)
            assertNull("this would have ended the app: $crash", crash)
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(handler)
            deleteTestFiles()
        }
    }

    private val downloads = MediaStore.Downloads.EXTERNAL_CONTENT_URI

    private fun deleteTestFiles() = app.contentResolver.delete(downloads, TEST_FILES, null)

    // The app around the page

    @Test fun aHostThatDoesNotAnswerLeadsBackToTheAddressWithTheReason() {
        onActivity { it.connect("https://127.0.0.1:9/", desktop = true) }
        waitUntil("the address form is back") { onActivity { it.page } == null }
        onActivity {
            assertEquals(View.VISIBLE, it.findViewById<View>(R.id.form).visibility)
            assertTrue(it.findViewById<TextView>(R.id.message).text.contains("ERR_"))
        }
    }

    @Test fun aPageThatAndroidClosesIsOpenedAgainAndTheUserIsTold() {
        openKeyPage("macos")
        val before = onActivity { it.page }
        // What the tablet does to the page when memory is short.
        instrumentation.uiAutomation.executeAndWaitForEvent(
            { onActivity { it.page!!.loadUrl("chrome://kill") } },
            {
                it.eventType == AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED &&
                    app.getString(R.string.page_reopened) in it.text.map(CharSequence::toString)
            },
            30_000,
        )
        assertNotSame(before, onActivity { it.page })
        waitForPage("window.ready === true")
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
        // Only a real tap opens a new tab, which in a WebView means this page is replaced.
        js("addEventListener('click', (event) => { window.clicked = event.target.id; })")
        val tab = JSONArray(js("(({ x, y, width, height }) => [x + width / 2, y + height / 2])(document.getElementById('tab').getBoundingClientRect())"))
        val corner = IntArray(2)
        val density = onActivity { it.page!!.getLocationOnScreen(corner); it.resources.displayMetrics.density }
        shell("input tap ${corner[0] + tab.getDouble(0) * density} ${corner[1] + tab.getDouble(1) * density}")
        waitForPage("window.clicked", "\"tab\"")
        SystemClock.sleep(1_000)
        assertEquals("true", js("window.ready"))
    }

    @Test fun aBarThatAndroidKeepsDoesNotCoverThePage() {
        openKeyPage("macos")
        onActivity {
            val container = it.findViewById<View>(R.id.page_container)
            assertEquals("full screen", 0, container.paddingTop)
            container.dispatchApplyWindowInsets(
                WindowInsets.Builder().setInsets(WindowInsets.Type.captionBar(), Insets.of(0, 40, 0, 0)).build(),
            )
            assertEquals("in a window", 40, container.paddingTop)
        }
    }

    @Test fun turningTheTabletKeepsTheSession() {
        openKeyPage("macos")
        val before = onActivity { it.page }
        whileTurned {
            assertSame(before, onActivity { it.page })
            assertEquals("true", js("window.ready"))
        }
    }

    @Test fun movingToAnotherScreenKeepsTheSession() {
        openKeyPage("macos")
        val before = onActivity { it.page }
        val task = onActivity { it.taskId }
        // Android draws this screen in a window of its own; to an app it is a second monitor.
        shell("settings put global overlay_display_devices 1280x720/160")
        try {
            val displays = app.getSystemService(DisplayManager::class.java)
            waitUntil("there is a second screen") { displays.displays.size > 1 }
            for (display in listOf(displays.displays.last().displayId, Display.DEFAULT_DISPLAY)) {
                shell("am display move-stack $task $display")
                waitUntil("the app is on screen $display") { onActivity { it.display?.displayId } == display }
                assertSame(before, onActivity { it.page })
                assertEquals("true", js("window.ready"))
            }
        } finally {
            shell("settings delete global overlay_display_devices")
        }
    }

    @Test fun aNewLookOfTheSystemKeepsTheSession() {
        openKeyPage("macos")
        val before = onActivity { it.page }
        // As with the colours of a new wallpaper, the system gets a resource overlay for this.
        val ways = mapOf(0 to "threebutton", 2 to "gestural")
        fun navigation() = onActivity {
            it.resources.getInteger(it.resources.getIdentifier("config_navBarInteractionMode", "integer", "android"))
        }
        fun navigateBy(way: Int) {
            shell("cmd overlay enable-exclusive --category com.android.internal.systemui.navbar.${ways[way]}")
            waitUntil("the tablet is used by ${ways[way]}") { navigation() == way }
        }
        val usual = navigation()
        try {
            navigateBy(ways.keys.first { it != usual })
            assertSame(before, onActivity { it.page })
            assertEquals("true", js("window.ready"))
        } finally {
            navigateBy(usual)
        }
    }

    @Test fun theFormFitsTheTabletAfterItIsTurned() {
        onActivity { it.findViewById<EditText>(R.id.address).setText("my-mac") }
        whileTurned {
            waitUntil("the address has room") { addressHasRoom() }
            assertEquals("my-mac", onActivity { it.findViewById<TextView>(R.id.address).text.toString() })
        }
    }

    @Test fun theFormFitsAfterASessionInWhichTheTabletWasTurned() {
        openKeyPage("macos")
        whileTurned {
            onActivity { it.onFailed("the reason") }
            waitUntil("the address has room") { addressHasRoom() }
            onActivity {
                assertTrue(it.findViewById<TextView>(R.id.message).text.contains("the reason"))
            }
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

    private companion object {
        /** Only files the tests made: the app under test may be the one in use on this tablet. */
        const val TEST_FILES = "_display_name LIKE '시험%'"

        const val RIGHT_ALT = KeyEvent.META_ALT_ON or KeyEvent.META_ALT_RIGHT_ON
    }
}
