package cokacremote.viewer

import android.view.KeyEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HostPageRulesTest {
    private val hangul = Key(KeyEvent.KEYCODE_KANA, 122)

    @Test fun `the Korean-English key is the same key whatever the tablet calls it`() {
        for (code in listOf(KeyEvent.KEYCODE_LANGUAGE_SWITCH, KeyEvent.KEYCODE_KANA)) {
            assertEquals(hangul, replacementKey(code, "macos", koreanEnglishKey = true, koreanTablet = false))
            assertEquals(hangul, replacementKey(code, "windows", koreanEnglishKey = false, koreanTablet = true))
        }
    }

    @Test fun `a Mac that does not know that key gets Caps Lock, which can switch it`() {
        val capsLock = Key(KeyEvent.KEYCODE_CAPS_LOCK, 58)
        for (code in listOf(KeyEvent.KEYCODE_LANGUAGE_SWITCH, KeyEvent.KEYCODE_KANA)) {
            assertEquals(capsLock, replacementKey(code, "macos", koreanEnglishKey = false, koreanTablet = true))
        }
    }

    @Test fun `the right Alt is that key only on a Korean tablet and for a host that knows it`() {
        val right = KeyEvent.KEYCODE_ALT_RIGHT
        assertEquals(hangul, replacementKey(right, "macos", koreanEnglishKey = true, koreanTablet = true))
        assertNull(replacementKey(right, "macos", koreanEnglishKey = false, koreanTablet = true))
        assertNull(replacementKey(right, "macos", koreanEnglishKey = true, koreanTablet = false))
        assertNull(replacementKey(right, "windows", koreanEnglishKey = false, koreanTablet = true))
        assertNull(replacementKey(KeyEvent.KEYCODE_ALT_LEFT, "macos", koreanEnglishKey = true, koreanTablet = true))
    }

    @Test fun `without the right Alt the other modifiers stay`() {
        val right = KeyEvent.META_ALT_ON or KeyEvent.META_ALT_RIGHT_ON
        val others = KeyEvent.META_ALT_ON or KeyEvent.META_ALT_LEFT_ON or KeyEvent.META_SHIFT_ON
        assertEquals(0, withoutRightAlt(right))
        assertEquals(KeyEvent.META_SHIFT_ON, withoutRightAlt(right or KeyEvent.META_SHIFT_ON))
        assertEquals(others, withoutRightAlt(right or others))
        assertEquals(0, withoutRightAlt(0))
    }

    @Test fun `every other key is passed on as it is`() {
        for (code in listOf(KeyEvent.KEYCODE_A, KeyEvent.KEYCODE_TAB, KeyEvent.KEYCODE_ESCAPE, KeyEvent.KEYCODE_META_LEFT)) {
            assertNull(replacementKey(code, "macos", koreanEnglishKey = true, koreanTablet = true))
        }
    }

    @Test fun `the desktop layout asks for the desktop site as Chrome does`() {
        // The second is what Android 17 makes of the first: the same for every tablet.
        for (system in listOf("Linux; Android 16; TB000 Build/AB1.2; wv", "Linux; Android 10; K; wv")) {
            assertEquals(
                "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/143.0.0.0 Safari/537.36",
                desktopUserAgent(
                    "Mozilla/5.0 ($system) AppleWebKit/537.36 (KHTML, like Gecko) " +
                        "Version/4.0 Chrome/143.0.0.0 Mobile Safari/537.36",
                ),
            )
        }
    }

    @Test fun `a downloaded file keeps its Korean name`() = assertEquals(
        "보고서 1+2.pdf",
        downloadName("attachment; filename=\"___ 1+2.pdf\"; filename*=UTF-8''%EB%B3%B4%EA%B3%A0%EC%84%9C%201+2.pdf"),
    )

    @Test fun `a file name cannot leave the download folder`() {
        assertEquals("passwd", downloadName("attachment; filename*=UTF-8''..%2F..%2Fpasswd"))
        for (header in listOf(null, "attachment", "attachment; filename*=UTF-8''..", "attachment; filename*=UTF-8''%ZZ")) {
            assertEquals(header, "download", downloadName(header))
        }
    }
}
