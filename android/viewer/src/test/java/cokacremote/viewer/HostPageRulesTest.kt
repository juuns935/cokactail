package cokacremote.viewer

import android.view.KeyEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HostPageRulesTest {
    private val capsLock = Key(KeyEvent.KEYCODE_CAPS_LOCK, 58)
    private val hangul = Key(KeyEvent.KEYCODE_KANA, 122)

    @Test fun `the Korean-English key becomes Caps Lock on a Mac, which has no such key`() {
        assertEquals(capsLock, replacementKey(KeyEvent.KEYCODE_LANGUAGE_SWITCH, "macos"))
        assertEquals(capsLock, replacementKey(KeyEvent.KEYCODE_KANA, "macos"))
    }

    @Test fun `the Korean-English key keeps its meaning on other hosts`() {
        assertEquals(hangul, replacementKey(KeyEvent.KEYCODE_LANGUAGE_SWITCH, "windows"))
        assertEquals(hangul, replacementKey(KeyEvent.KEYCODE_LANGUAGE_SWITCH, null))
    }

    @Test fun `every other key is passed on as it is`() {
        for (code in listOf(KeyEvent.KEYCODE_A, KeyEvent.KEYCODE_TAB, KeyEvent.KEYCODE_ESCAPE, KeyEvent.KEYCODE_META_LEFT)) {
            assertNull(replacementKey(code, "macos"))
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
