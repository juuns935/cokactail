package cokacremote.host

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress

class TailnetTest {
    private fun ip(text: String): InetAddress = InetAddress.getByName(text)

    @Test fun `only the ranges of Tailscale count`() {
        for (own in listOf("100.64.0.0", "100.101.102.103", "100.127.255.255", "fd7a:115c:a1e0::1", "fd7a:115c:a1e0:ab12:4843:cd96:6265:6667"))
            assertTrue(own, isTailscale(ip(own)))
        for (other in listOf("100.63.255.255", "100.128.0.0", "192.168.0.5", "10.0.0.1", "127.0.0.1", "0.0.0.0", "fd7a:115c:a1e1::1", "fe80::1", "::1"))
            assertFalse(other, isTailscale(ip(other)))
    }

    @Test fun `the interface of Tailscale has an address of each kind`() {
        val own = listOf(ip("fe80::1"), ip("100.101.102.103"), ip("fd7a:115c:a1e0::1"))
        assertEquals(Link("tun0", ip("100.101.102.103"), ip("fd7a:115c:a1e0::1")), tailscaleLink("tun0", own))
    }

    @Test fun `another network with an address of that range is not Tailscale`() {
        // Phone companies and other VPNs give out 100.64.0.0/10 as well.
        assertNull(tailscaleLink("rmnet0", listOf(ip("100.70.1.2"))))
        assertNull(tailscaleLink("tun0", listOf(ip("100.96.0.12"), ip("2606:4700:110::1"))))
        assertNull(tailscaleLink("wlan0", listOf(ip("192.168.0.5"))))
        assertNull(tailscaleLink("tun0", listOf(ip("fd7a:115c:a1e0::1"))))
        assertNull(tailscaleLink(null, listOf(ip("100.101.102.103"), ip("fd7a:115c:a1e0::1"))))
        assertNull(tailscaleLink("tun0", emptyList()))
    }

    @Test fun `an address is typed as in the viewer`() {
        assertEquals("https://tablet.tailnet.ts.net:7443", webOrigin(" Tablet.tailnet.ts.net "))
        assertEquals("https://mac.tailnet.ts.net:8443", webOrigin("https://mac.tailnet.ts.net:8443/display/1"))
        assertEquals("https://mac.tailnet.ts.net", webOrigin("mac.tailnet.ts.net:443"))
        assertEquals("https://100.101.102.103:7443", webOrigin("100.101.102.103"))
        for (wrong in listOf("", "http://mac.tailnet.ts.net", "a b", "https://", "https://user@mac.tailnet.ts.net", "*", "[fd7a:115c:a1e0::1]", "100.064.0.1"))
            assertNull(wrong, webOrigin(wrong))
    }

    @Test fun `a certificate names the host alone`() {
        assertEquals("tablet.tailnet.ts.net", hostOf("https://tablet.tailnet.ts.net:7443"))
        assertEquals("tablet.tailnet.ts.net", hostOf("https://tablet.tailnet.ts.net"))
        assertEquals("tablet.tailnet.ts.net", hostOf(webOrigin("tablet.tailnet.ts.net.")!!))
        assertEquals("100.101.102.103", hostOf("https://100.101.102.103:7443"))
    }
}
