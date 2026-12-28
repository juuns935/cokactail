package cokacremote.host

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.KeyPairGenerator
import java.time.Duration
import java.time.Instant
import java.util.Date

class CertificateTest {
    private val pair = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()
    private val now = Instant.parse("2026-12-29T00:00:00Z")
    private val names = listOf("100.101.102.103", "tablet.tailnet.ts.net")
    private val made = selfSigned(pair.public, pair.private, names, now)

    @Test fun `it is signed with its own key and names the host`() {
        made.verify(pair.public)
        assertEquals(setOf(listOf<Any>(7, "100.101.102.103"), listOf<Any>(2, "tablet.tailnet.ts.net")), made.subjectAlternativeNames.toSet())
        assertEquals(listOf("1.3.6.1.5.5.7.3.1"), made.extendedKeyUsage)
        assertEquals("not a certificate authority", -1, made.basicConstraints)
        assertArrayEquals(pair.public.encoded, made.publicKey.encoded)
    }

    @Test fun `it is valid for no longer than Apple accepts`() {
        val days = Duration.between(made.notBefore.toInstant(), made.notAfter.toInstant()).toDays()
        assertTrue("$days", days in 390..397)
        made.checkValidity(Date.from(now))
        // Clocks differ a little between devices.
        made.checkValidity(Date.from(now.minus(Duration.ofHours(1))))
    }

    @Test fun `it is renewed a month before its end and when the names change`() {
        assertTrue(serves(made, names, now))
        assertTrue("the order does not matter", serves(made, names.reversed(), now))
        assertTrue(serves(made, names, now.plus(Duration.ofDays(360))))
        assertFalse(serves(made, names, now.plus(Duration.ofDays(370))))
        assertFalse(serves(made, names + "mac.tailnet.ts.net", now))
        assertFalse(serves(made, names.take(1), now))
        assertFalse("from a clock that was wrong", serves(made, names, now.minus(Duration.ofDays(30))))
    }

    @Test fun `two certificates of one key are told apart`() {
        assertFalse(made.serialNumber == selfSigned(pair.public, pair.private, names, now).serialNumber)
        assertTrue(made.serialNumber.signum() > 0)
    }
}
