package cokacremote.viewer

import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.CertPathValidator
import java.security.cert.CertificateFactory
import java.security.cert.PKIXParameters
import java.security.cert.TrustAnchor
import java.security.cert.X509Certificate
import java.time.Instant
import java.util.Date
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManagerFactory

private const val TLS_SERVER = "1.3.6.1.5.5.7.3.1"
private val IPV4 = Regex("""\d{1,3}(\.\d{1,3}){3}""")

/**
 * The authorities behind the certificate that a host shows first, its own root last; null if they
 * do not vouch for it. Whether that is the right root only the user can tell, by its [fingerprint].
 */
internal fun authorityOf(shown: List<X509Certificate>, host: String, now: Instant): List<X509Certificate>? {
    val root = shown.lastOrNull() ?: return null
    if (root.basicConstraints < 0 || runCatching { root.verify(root.publicKey) }.isFailure) return null
    return shown.drop(1).takeIf { vouches(it, shown[0], host, now) }
}

/** Whether these authorities, the root last, vouch for the certificate as this host's, now. */
internal fun vouches(authority: List<X509Certificate>, certificate: X509Certificate, host: String, now: Instant): Boolean {
    // 7 is an address, 2 a name. Such a host names itself in full, without a wildcard.
    if (listOf(if (IPV4.matches(host)) 7 else 2, host) !in certificate.subjectAlternativeNames.orEmpty()) return false
    if (TLS_SERVER !in certificate.extendedKeyUsage.orEmpty()) return false
    return try {
        CertPathValidator.getInstance("PKIX").validate(
            CertificateFactory.getInstance("X.509").generateCertPath(listOf(certificate) + authority.dropLast(1)),
            PKIXParameters(setOf(TrustAnchor(authority.last(), null))).apply {
                isRevocationEnabled = false // There is no list of revoked ones to ask for.
                date = Date.from(now)
            },
        )
        true
    } catch (_: GeneralSecurityException) {
        false
    }
}

/** As CokacRemote Host shows it. */
internal fun fingerprint(certificate: X509Certificate): String =
    MessageDigest.getInstance("SHA-256").digest(certificate.encoded).joinToString(":") { "%02X".format(it) }

/** Makes connections to a host with these authorities, and to no other. */
internal fun socketsFor(authority: List<X509Certificate>): SSLSocketFactory {
    val trusted = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
        load(null)
        setCertificateEntry("root", authority.last())
    }
    val managers = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(trusted) }.trustManagers
    return SSLContext.getInstance("TLS").apply { init(null, managers, null) }.socketFactory
}
