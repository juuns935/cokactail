package cokacremote.host

import java.io.ByteArrayInputStream
import java.math.BigInteger
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

// Apple's devices refuse a certificate that is valid for more than 398 days.
private val LIFE = Duration.ofDays(396)
private val RENEW_BEFORE = Duration.ofDays(30)
private val UTC_TIME = DateTimeFormatter.ofPattern("yyMMddHHmmss'Z'").withZone(ZoneOffset.UTC)
internal val IPV4 = Regex("""\d{1,3}(\.\d{1,3}){3}""")

private const val SEQUENCE = 0x30
private const val SET = 0x31
private const val OID = 0x06
private const val OCTETS = 0x04

/**
 * A certificate for these host names and IPv4 addresses, signed with its own key. Android can make
 * one for a key in its keystore, but not one that says which hosts it is for, and browsers ask
 * for that. So it is put together here, as RFC 5280 describes it.
 */
internal fun selfSigned(public: PublicKey, private: PrivateKey, names: List<String>, now: Instant): X509Certificate {
    val from = now.minus(Duration.ofDays(1))
    val algorithm = der(SEQUENCE, der(OID, "2A8648CE3D040302")) // ecdsa-with-SHA256
    val name = der(SEQUENCE, der(SET, der(SEQUENCE, der(OID, "550403"), der(0x0C, "CokacRemote".toByteArray())))) // CN
    val hosts = names.map {
        if (IPV4.matches(it)) der(0x87, it.split('.').map { part -> part.toInt().toByte() }.toByteArray()) else der(0x82, it.toByteArray())
    }
    val body = der(
        SEQUENCE,
        der(0xA0, der(0x02, byteArrayOf(2))), // version 3
        der(0x02, BigInteger(120, SecureRandom()).setBit(120).toByteArray()),
        algorithm,
        name,
        der(SEQUENCE, der(0x17, UTC_TIME.format(from).toByteArray()), der(0x17, UTC_TIME.format(from.plus(LIFE)).toByteArray())),
        name,
        public.encoded,
        der(
            0xA3,
            der(
                SEQUENCE,
                der(SEQUENCE, der(OID, "551D11"), der(OCTETS, der(SEQUENCE, *hosts.toTypedArray()))), // subjectAltName
                der(SEQUENCE, der(OID, "551D13"), der(0x01, byteArrayOf(-1)), der(OCTETS, der(SEQUENCE))), // basicConstraints: no CA
                der(SEQUENCE, der(OID, "551D25"), der(OCTETS, der(SEQUENCE, der(OID, "2B06010505070301")))), // for TLS servers
            ),
        ),
    )
    val signature = Signature.getInstance("SHA256withECDSA").run {
        initSign(private)
        update(body)
        sign()
    }
    val whole = der(SEQUENCE, body, algorithm, der(0x03, byteArrayOf(0) + signature))
    return CertificateFactory.getInstance("X.509").generateCertificate(ByteArrayInputStream(whole)) as X509Certificate
}

/** Whether the certificate is for exactly these names and good for a while yet. */
internal fun serves(certificate: X509Certificate, names: List<String>, now: Instant): Boolean =
    now.isAfter(certificate.notBefore.toInstant()) &&
        now.plus(RENEW_BEFORE).isBefore(certificate.notAfter.toInstant()) &&
        certificate.subjectAlternativeNames.orEmpty().map { it[1] }.toSet() == names.toSet()

private fun der(tag: Int, hex: String) = der(tag, hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray())

private fun der(tag: Int, vararg parts: ByteArray): ByteArray {
    val size = parts.sumOf { it.size }
    val length = if (size < 128) byteArrayOf(size.toByte()) else {
        val bytes = BigInteger.valueOf(size.toLong()).toByteArray().dropWhile { it == 0.toByte() }.toByteArray()
        byteArrayOf((0x80 or bytes.size).toByte()) + bytes
    }
    return parts.fold(byteArrayOf(tag.toByte()) + length) { all, part -> all + part }
}
