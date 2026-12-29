package cokacremote.viewer

import cokacremote.host.issue
import cokacremote.host.makeAuthority
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.time.Duration
import java.time.Instant
import java.util.HexFormat
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import kotlin.concurrent.thread

/** With certificates as CokacRemote Host makes them. */
class HostCertificateTest {
    private val now = Instant.parse("2026-12-29T00:00:00Z")
    private val name = "tablet.tailnet.ts.net"
    private val address = "100.101.102.103"
    private val server = pair()

    private fun pair() = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()

    private inner class Authority(private val now: Instant = this.now) {
        val signer = pair()
        val root = pair()
        val chain = makeAuthority(listOf(address, name), root, signer.public, now)
        fun issue(vararg names: String = arrayOf(address, name), at: Instant = now) =
            issue(names.toList(), server.public, chain[0], signer.private, at)
    }

    private val host = Authority()
    private val shown = listOf(host.issue()) + host.chain

    private fun found(shown: List<X509Certificate>, by: String = name, at: Instant = now) = authorityOf(shown, by, at)

    @Test fun `a host shows the authority behind its certificate`() {
        assertEquals(host.chain, found(shown))
        assertEquals(host.chain, found(shown, address))
        assertEquals("the same name, in full", host.chain, found(shown, "$name."))
    }

    @Test fun `the user is not asked about what does not hang together`() {
        val other = Authority()
        assertNull("nothing", found(emptyList()))
        assertNull("a certificate alone", found(shown.take(1)))
        assertNull("an authority alone", found(host.chain.takeLast(1)))
        assertFalse("nobody", vouches(emptyList(), shown[0], name, now))
        assertNull("no root", found(shown.take(2)))
        assertNull("the root of another", found(shown.take(2) + other.chain[1]))
        assertNull("another issuer", found(listOf(shown[0], other.chain[0], host.chain[1])))
        assertNull("a certificate of another", found(listOf(other.issue()) + host.chain))
        assertNull("another name", found(shown, "mac.tailnet.ts.net"))
        assertNull("another address", found(shown, "100.101.102.104"))
        assertNull("a year later", found(shown, at = now.plus(Duration.ofDays(400))))
        assertNull("an authority as a server", found(listOf(host.chain[0], host.chain[1])))
        val noAuthority = changed(host.chain[1], "0101FF020101", "010100020101", host.root)
        assertEquals(-1, noAuthority.basicConstraints)
        assertNull("a root that is no authority", found(listOf(shown[0], host.chain[0], noAuthority)))
        val forClients = changed(shown[0], "2B06010505070301", "2B06010505070302", host.signer)
        assertNull("not a certificate for servers", found(listOf(forClients) + host.chain))
    }

    /** The certificate with other bytes in it, signed again. */
    private fun changed(certificate: X509Certificate, from: String, to: String, signer: KeyPair): X509Certificate {
        val hex = HexFormat.of().withUpperCase()
        fun der(tag: String, content: String) = "${tag}82%04X".format(content.length / 2) + content
        val old = hex.formatHex(certificate.tbsCertificate)
        assertTrue(from in old)
        val body = old.replace(from, to)
        val signature = Signature.getInstance(certificate.sigAlgName).run {
            initSign(signer.private)
            update(hex.parseHex(body))
            hex.formatHex(sign())
        }
        val whole = der("30", body + "300A06082A8648CE3D040302" + der("03", "00$signature"))
        return CertificateFactory.getInstance("X.509").generateCertificate(hex.parseHex(whole).inputStream()) as X509Certificate
    }

    @Test fun `an accepted host is known by its authority`() {
        assertTrue(vouches(host.chain, shown[0], name, now))
        val later = now.plus(Duration.ofDays(800))
        assertTrue("after its renewal", vouches(host.chain, host.issue(at = later), name, later))
        assertFalse("not renewed", vouches(host.chain, shown[0], name, later))
        assertFalse("another authority", vouches(host.chain, Authority().issue(), name, now))
        assertFalse("another name", vouches(host.chain, shown[0], "mac.tailnet.ts.net", now))
        assertFalse("a name as an address", vouches(host.chain, host.issue(name), address, now))
        assertFalse("a name it may not vouch for", vouches(host.chain, host.issue("mac.tailnet.ts.net"), "mac.tailnet.ts.net", now))
        assertFalse("the authority itself", vouches(host.chain, host.chain[0], name, now))
    }

    @Test fun `files come from the accepted host only`() {
        // Java's own check goes by the clock of the computer.
        val today = Authority(Instant.now())
        assertTrue(connects(today, socketsFor(today.chain)))
        assertFalse(connects(today, socketsFor(Authority(Instant.now()).chain)))
    }

    private fun connects(host: Authority, sockets: SSLSocketFactory): Boolean {
        val keys = KeyStore.getInstance("PKCS12").apply {
            load(null)
            setKeyEntry("server", server.private, CharArray(0), (listOf(host.issue()) + host.chain).toTypedArray())
        }
        val managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(keys, CharArray(0)) }
        val context = SSLContext.getInstance("TLS").apply { init(managers.keyManagers, null, null) }
        context.serverSocketFactory.createServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { listening ->
            thread { runCatching { listening.accept().use { it.getInputStream().read() } } }
            return sockets.createSocket(listening.inetAddress, listening.localPort).use { runCatching { (it as SSLSocket).startHandshake() }.isSuccess }
        }
    }

    @Test fun `both apps show the same fingerprint`() = assertEquals(cokacremote.host.fingerprint(host.chain[1]), fingerprint(host.chain[1]))
}
