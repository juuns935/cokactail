package cokacremote.host

import java.io.ByteArrayInputStream
import java.math.BigInteger
import java.security.KeyPair
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

// Apple's devices refuse a server's certificate that is valid for more than 398 days.
private val LIFE = Duration.ofDays(396)
private val AUTHORITY_LIFE = Duration.ofDays(3650)
private val RENEW_BEFORE = Duration.ofDays(30)
// Clocks differ a little between devices.
private val EARLIER = Duration.ofDays(1)
// ponytail: this form of a time ends with 2049, RFC 5280 has another for what comes after.
private val UTC_TIME = DateTimeFormatter.ofPattern("yyMMddHHmmss'Z'").withZone(ZoneOffset.UTC)
private val MADE = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.systemDefault())
internal val IPV4 = Regex("""\d{1,3}(\.\d{1,3}){3}""")

private const val SEQUENCE = 0x30
private const val SET = 0x31
private const val OID = 0x06
private const val OCTETS = 0x04
private const val INTEGER = 0x02
private const val NAME_CONSTRAINTS = "2.5.29.30"

/**
 * What vouches for this host on other devices: the issuer, which signs the certificates of the
 * server, and the root, which the user installs there. Both are for servers with these host names
 * and IPv4 addresses only. Chrome on Android disregards that in a root that the user installed, and
 * heeds it in the issuer. So the key of the root must be thrown away after this: then there is no
 * key that could vouch for anybody else.
 *
 * Android can make certificates for keys in its keystore, but not with any of this in them. So they
 * are put together here, as RFC 5280 describes it.
 */
internal fun makeAuthority(names: List<String>, root: KeyPair, issuer: PublicKey, now: Instant): List<X509Certificate> {
    val (hosts, addresses) = names.partition { !IPV4.matches(it) }
    // The user finds it by this name on a device, also next to an older one. With " issuer" it is 64 characters at most, as it has to be.
    val name = "CokacRemote ${(hosts + addresses)[0].let { if (it in hosts) it.substringBefore('.') else it }.take(28)} ${MADE.format(now)}"
    // Where one kind of name is not mentioned, all of that kind are allowed. Nobody has either of these.
    val allowed = der(0xA0, *(hosts.ifEmpty { listOf("invalid") } + addresses.ifEmpty { listOf("0.0.0.0") }).map(::subtree).toTypedArray())
    val from = now.minus(EARLIER)
    fun authority(subject: String, public: PublicKey, below: Int) = sign(
        root.private, root.public, commonName(name), commonName(subject), public, from, from.plus(AUTHORITY_LIFE),
        extension("551D13", der(SEQUENCE, der(0x01, byteArrayOf(-1)), der(INTEGER, byteArrayOf(below.toByte()))), critical = true), // basicConstraints: a CA
        extension("551D0F", der(0x03, byteArrayOf(2, 4)), critical = true), // keyUsage: signs certificates
        extension("551D1E", der(SEQUENCE, allowed), critical = true), // nameConstraints
        extension("551D0E", der(OCTETS, keyId(public))), // subjectKeyIdentifier
    )
    return listOf(authority("$name issuer", issuer, 0), authority(name, root.public, 1))
}

/** A certificate for a server with these names, from the [issuer] whose key this is. */
internal fun issue(names: List<String>, public: PublicKey, issuer: X509Certificate, key: PrivateKey, now: Instant): X509Certificate {
    val from = now.minus(EARLIER)
    val hosts = names.map { if (IPV4.matches(it)) der(0x87, address(it)) else der(0x82, it.toByteArray()) }
    return sign(
        // Some take this name for a host's, which the issuer may not sign for. A space keeps them from it.
        key, issuer.publicKey, issuer.subjectX500Principal.encoded, commonName("CokacRemote server"), public,
        from, minOf(from.plus(LIFE), issuer.notAfter.toInstant()),
        extension("551D11", der(SEQUENCE, *hosts.toTypedArray())), // subjectAltName
        extension("551D13", der(SEQUENCE), critical = true), // basicConstraints: no CA
    )
}

/** Whether an authority may sign for exactly this name. */
internal fun permits(authority: X509Certificate, name: String): Boolean =
    // No name contains such an entry by chance: its second and third byte are not of a host name.
    String(subtree(name), Charsets.ISO_8859_1) in String(authority.getExtensionValue(NAME_CONSTRAINTS) ?: ByteArray(0), Charsets.ISO_8859_1)

/** Whether the certificate is from this issuer, for exactly these names, and good for a while yet. */
internal fun serves(certificate: X509Certificate, issuer: X509Certificate, names: List<String>, now: Instant): Boolean {
    val end = certificate.notAfter.toInstant()
    // One that ends with its issuer has no better successor.
    val renewal = if (certificate.notAfter == issuer.notAfter) end else end.minus(RENEW_BEFORE)
    return now.isAfter(certificate.notBefore.toInstant()) && now.isBefore(renewal) &&
        certificate.subjectAlternativeNames.orEmpty().map { it[1] }.toSet() == names.toSet() &&
        runCatching { certificate.verify(issuer.publicKey) }.isSuccess
}

/** Other devices show the same for the certificate. */
internal fun fingerprint(certificate: X509Certificate): String = sha256(certificate.encoded).joinToString(":") { "%02X".format(it) }

private fun sign(
    key: PrivateKey, signer: PublicKey, issuer: ByteArray, subject: ByteArray, public: PublicKey, from: Instant, to: Instant, vararg extensions: ByteArray,
): X509Certificate {
    val algorithm = der(SEQUENCE, der(OID, "2A8648CE3D040302")) // ecdsa-with-SHA256
    val body = der(
        SEQUENCE,
        der(0xA0, der(INTEGER, byteArrayOf(2))), // version 3
        der(INTEGER, BigInteger(120, SecureRandom()).setBit(120).toByteArray()),
        algorithm,
        issuer,
        der(SEQUENCE, der(0x17, UTC_TIME.format(from).toByteArray()), der(0x17, UTC_TIME.format(to).toByteArray())),
        subject,
        public.encoded,
        der(
            0xA3,
            der(
                SEQUENCE, *extensions,
                extension("551D25", der(SEQUENCE, der(OID, "2B06010505070301"))), // extendedKeyUsage: for TLS servers
                extension("551D23", der(SEQUENCE, der(0x80, keyId(signer)))), // authorityKeyIdentifier
            ),
        ),
    )
    val signature = Signature.getInstance("SHA256withECDSA").run {
        initSign(key)
        update(body)
        sign()
    }
    val whole = der(SEQUENCE, body, algorithm, der(0x03, byteArrayOf(0) + signature))
    return CertificateFactory.getInstance("X.509").generateCertificate(ByteArrayInputStream(whole)) as X509Certificate
}

private fun extension(id: String, value: ByteArray, critical: Boolean = false) =
    der(SEQUENCE, der(OID, id), if (critical) der(0x01, byteArrayOf(-1)) else ByteArray(0), der(OCTETS, value))

private fun commonName(name: String) = der(SEQUENCE, der(SET, der(SEQUENCE, der(OID, "550403"), der(0x0C, name.toByteArray()))))

/** One allowed name in nameConstraints. An address comes with a mask, here for itself alone. */
private fun subtree(name: String) =
    der(SEQUENCE, if (IPV4.matches(name)) der(0x87, address(name), ByteArray(4) { -1 }) else der(0x82, name.toByteArray()))

private fun address(name: String) = name.split('.').map { it.toInt().toByte() }.toByteArray()

private fun keyId(public: PublicKey) = sha256(public.encoded).copyOf(20)

private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)

private fun der(tag: Int, hex: String) = der(tag, hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray())

private fun der(tag: Int, vararg parts: ByteArray): ByteArray {
    val size = parts.sumOf { it.size }
    val length = if (size < 128) byteArrayOf(size.toByte()) else {
        val bytes = BigInteger.valueOf(size.toLong()).toByteArray().dropWhile { it == 0.toByte() }.toByteArray()
        byteArrayOf((0x80 or bytes.size).toByte()) + bytes
    }
    return parts.fold(byteArrayOf(tag.toByte()) + length) { all, part -> all + part }
}
