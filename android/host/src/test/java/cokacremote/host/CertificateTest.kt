package cokacremote.host

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.KeyPairGenerator
import java.security.cert.CertPathValidator
import java.security.cert.CertPathValidatorException
import java.security.cert.CertificateFactory
import java.security.cert.PKIXParameters
import java.security.cert.TrustAnchor
import java.security.cert.X509Certificate
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Date

class CertificateTest {
    private val now = Instant.parse("2026-12-29T00:00:00Z")
    private val names = listOf("100.101.102.103", "tablet.tailnet.ts.net")
    private val server = pair()
    private val signer = pair()
    private val authority = makeAuthority(names, pair(), signer.public, now)
    private val issuer = authority[0]
    private val root = authority[1]
    private val made = issue(names)

    private fun pair() = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()

    private fun issue(names: List<String>, at: Instant = now) = issue(names, server.public, issuer, signer.private, at)

    private fun days(certificate: X509Certificate) = Duration.between(certificate.notBefore.toInstant(), certificate.notAfter.toInstant()).toDays()

    /** What Java's own check says about it where only the root is installed; null if nothing. */
    private fun refusal(certificate: X509Certificate, at: Instant = now, chain: List<X509Certificate> = authority): String? = try {
        CertPathValidator.getInstance("PKIX").validate(
            CertificateFactory.getInstance("X.509").generateCertPath(listOf(certificate) + chain.dropLast(1)),
            PKIXParameters(setOf(TrustAnchor(chain.last(), null))).apply {
                isRevocationEnabled = false
                date = Date.from(at)
            },
        )
        null
    } catch (e: CertPathValidatorException) {
        "${e.reason}: ${e.message}"
    }

    @Test fun `whoever installed the root trusts the server`() {
        assertNull(refusal(made))
        assertEquals(setOf(listOf<Any>(7, "100.101.102.103"), listOf<Any>(2, "tablet.tailnet.ts.net")), made.subjectAlternativeNames.toSet())
        assertEquals(listOf("1.3.6.1.5.5.7.3.1"), made.extendedKeyUsage)
        assertEquals("not a certificate authority", -1, made.basicConstraints)
        assertArrayEquals(server.public.encoded, made.publicKey.encoded)
        assertTrue(made.serialNumber.signum() > 0)
        assertNotEquals("two certificates of one key are told apart", made.serialNumber, issue(names).serialNumber)
    }

    // Chrome on Android disregards what a root that the user installed says about names. It heeds the issuer.
    @Test fun `the issuer cannot vouch for anybody else`() {
        for (other in listOf("mac.tailnet.ts.net", "tailnet.ts.net", "ts.net", "example.com", "tablet", "100.101.102.104", "192.168.0.1"))
            for (all in listOf(listOf(other), names + other)) assertTrue("$all", "INVALID_NAME" in refusal(issue(all)).orEmpty())
    }

    @Test fun `without a name it vouches for no name at all and without an address for no address`() {
        for ((own, other) in listOf(names, names.reversed())) {
            val alone = makeAuthority(listOf(own), pair(), signer.public, now)
            fun refusal(vararg names: String) = refusal(issue(names.toList(), server.public, alone[0], signer.private, now), chain = alone)
            assertNull(refusal(own))
            assertTrue("INVALID_NAME" in refusal(other).orEmpty())
            assertTrue("INVALID_NAME" in refusal(own, other).orEmpty())
        }
    }

    @Test fun `both authorities say what they are for`() {
        for ((certificate, below) in listOf(root to 1, issuer to 0)) {
            assertEquals("authorities below it", below, certificate.basicConstraints)
            assertEquals("signs certificates and nothing else", listOf(5), certificate.keyUsage.indices.filter { certificate.keyUsage[it] })
            assertEquals("of servers", listOf("1.3.6.1.5.5.7.3.1"), certificate.extendedKeyUsage)
            assertTrue("the names are binding", "2.5.29.30" in certificate.criticalExtensionOIDs)
            for (name in names) assertTrue(name, permits(certificate, name))
        }
        assertArrayEquals("the same names, for those who heed them in a root", issuer.getExtensionValue("2.5.29.30"), root.getExtensionValue("2.5.29.30"))
        root.verify(root.publicKey)
        // The day and time tell it from one that was made before.
        val made = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.systemDefault()).format(now)
        assertEquals("CN=CokacRemote tablet $made", root.subjectX500Principal.name)
        assertNotEquals(root.subjectX500Principal, issuer.subjectX500Principal)
    }

    @Test fun `a long name fits`() {
        val long = "a".repeat(63) + ".tailnet.ts.net"
        val (issuer, root) = makeAuthority(listOf(long) + names, pair(), signer.public, now)
        // RFC 5280 allows 64 characters.
        for (one in listOf(issuer, root)) assertTrue(one.subjectX500Principal.name.removePrefix("CN=").length <= 64)
        assertTrue(permits(issuer, long))
    }

    @Test fun `the authority tells which names it is for`() {
        for (name in names) assertTrue(name, permits(issuer, name))
        for (name in listOf("mac.tailnet.ts.net", "tailnet.ts.net", "ablet.tailnet.ts.net", "a.tablet.tailnet.ts.net", "100.101.102.10", "invalid"))
            assertFalse(name, permits(issuer, name))
    }

    @Test fun `the server's certificate is valid for no longer than Apple accepts`() {
        assertTrue("${days(made)}", days(made) in 390..397)
        made.checkValidity(Date.from(now))
        // Clocks differ a little between devices.
        made.checkValidity(Date.from(now.minus(Duration.ofHours(1))))
    }

    @Test fun `it is renewed every year for whoever installed the root once`() {
        var at = now
        repeat(9) {
            at = at.plus(Duration.ofDays(364))
            val next = issue(names, at)
            assertNull("$at", refusal(next, at))
            assertNull("$at", refusal(next, at.plus(Duration.ofDays(364))))
        }
        assertTrue("the one of the first year", "EXPIRED" in refusal(made, at).orEmpty())
    }

    @Test fun `no certificate outlives its authority`() {
        val late = issuer.notAfter.toInstant().minus(Duration.ofDays(60))
        assertEquals(issuer.notAfter, issue(names, late).notAfter)
        assertEquals(root.notAfter, issuer.notAfter)
    }

    @Test fun `the last certificate of an authority is used to its end`() {
        val end = issuer.notAfter.toInstant()
        val last = issue(names, end.minus(Duration.ofDays(60)))
        assertTrue(serves(last, issuer, names, end.minus(Duration.ofDays(1))))
        assertFalse(serves(last, issuer, names, end.plus(Duration.ofDays(1))))
    }

    @Test fun `it is renewed a month before its end and when the names change`() {
        assertTrue(serves(made, issuer, names, now))
        assertTrue("the order does not matter", serves(made, issuer, names.reversed(), now))
        assertTrue(serves(made, issuer, names, now.plus(Duration.ofDays(360))))
        assertFalse(serves(made, issuer, names, now.plus(Duration.ofDays(370))))
        assertFalse(serves(made, issuer, names + "mac.tailnet.ts.net", now))
        assertFalse(serves(made, issuer, names.take(1), now))
        assertFalse("from a clock that was wrong", serves(made, issuer, names, now.minus(Duration.ofDays(30))))
        assertFalse("of another authority", serves(made, makeAuthority(names, pair(), pair().public, now)[0], names, now))
    }

    @Test fun `the fingerprint is the one that other devices show`() {
        assertTrue(fingerprint(root).matches(Regex("([0-9A-F]{2}:){31}[0-9A-F]{2}")))
        assertNotEquals(fingerprint(root), fingerprint(issuer))
    }
}
