package cokacremote.viewer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HostAddressTest {
    @Test fun `a bare name gets https and the port of the host`() =
        assertEquals("https://my-mac.tail1.ts.net:7443/", normalizeHost(" my-mac.tail1.ts.net "))

    @Test fun `a port that was typed is kept`() {
        for (port in listOf(7443, 8443)) {
            for (text in listOf("my-mac.tail1.ts.net:$port", "https://my-mac.tail1.ts.net:$port", "https://my-mac.tail1.ts.net:$port/")) {
                assertEquals(text, "https://my-mac.tail1.ts.net:$port/", normalizeHost(text))
            }
        }
    }

    @Test fun `the default port is left out, as in the origin of the page`() =
        assertEquals("https://my-mac.tail1.ts.net/", normalizeHost("https://my-mac.tail1.ts.net:443"))

    @Test fun `the path of a display link is kept`() =
        assertEquals("https://my-mac.tail1.ts.net:7443/display/2", normalizeHost("https://My-Mac.tail1.ts.net/display/2"))

    @Test fun `plain http is refused`() = assertNull(normalizeHost("http://my-mac.tail1.ts.net"))

    @Test fun `what is not an address is refused`() {
        for (text in listOf("", "  ", "a b", "javascript:alert(1)", "file:///sdcard/x", "https://")) {
            assertNull(text, normalizeHost(text))
        }
    }

    @Test fun `an address that hides its host behind a user name is refused`() =
        assertNull(normalizeHost("https://my-mac.tail1.ts.net@example.com/"))

    @Test fun `the last host comes first and is listed once`() =
        assertEquals(listOf("b", "a", "c"), withRecent(listOf("a", "b", "c"), "b"))

    @Test fun `five hosts are remembered`() =
        assertEquals(listOf("f", "a", "b", "c", "d"), withRecent(listOf("a", "b", "c", "d", "e"), "f"))

    @Test fun `an origin has no path`() =
        assertEquals("https://my-mac.tail1.ts.net:7443", originOf("https://my-mac.tail1.ts.net:7443/display/2"))

    @Test fun `an address of another kind has no origin`() {
        for (url in listOf("intent://x#Intent;end", "blob:https://a/1", "about:blank", "")) assertEquals("", originOf(url))
    }
}
