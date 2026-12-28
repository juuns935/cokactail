package cokacremote.viewer

import android.annotation.SuppressLint
import android.content.Context
import java.net.InetSocketAddress
import java.net.Socket
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.Base64
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager

private const val PATIENCE_MS = 10_000

/**
 * How each host has shown who it is: with a certificate that Android verifies, or with authorities
 * of its own that the user accepted for this one origin. A host stays with the way it began, so
 * that nobody gets in with the other.
 */
internal class KnownHosts(context: Context) {
    private val entries = context.getSharedPreferences("certificates", Context.MODE_PRIVATE)

    /** What the user accepted for this origin, the root last; null if nothing. */
    fun authority(origin: String): List<X509Certificate>? = entries.getString(origin, null)?.lines()?.filter { it.isNotEmpty() }
        ?.map { CertificateFactory.getInstance("X.509").generateCertificate(Base64.getDecoder().decode(it).inputStream()) as X509Certificate }
        ?.takeIf { it.isNotEmpty() }

    fun accept(origin: String, authority: List<X509Certificate>) =
        entries.edit().putString(origin, authority.joinToString("\n") { Base64.getEncoder().encodeToString(it.encoded) }).apply()

    fun wasVerified(origin: String): Boolean = entries.getString(origin, null) == ""

    fun rememberVerified(origin: String) {
        if (!entries.contains(origin)) entries.edit().putString(origin, "").apply()
    }

    fun hasAccepted(): Boolean = entries.all.values.any { it != "" }

    fun keepOnly(origins: List<String>) = entries.edit().apply { (entries.all.keys - origins.toSet()).forEach(::remove) }.apply()

    fun clear() = entries.edit().clear().apply()
}

/** Asks a host for its certificates and for nothing else: as this trusts none, there is no connection. */
internal fun certificatesOf(host: String, port: Int): List<X509Certificate> {
    var shown = emptyList<X509Certificate>()
    @SuppressLint("CustomX509TrustManager") // It looks at what the host shows, and refuses it.
    val nobody = object : X509TrustManager {
        override fun checkServerTrusted(chain: Array<X509Certificate>, type: String) {
            shown = chain.toList()
            throw CertificateException()
        }

        override fun checkClientTrusted(chain: Array<X509Certificate>, type: String) = throw CertificateException()
        override fun getAcceptedIssuers() = emptyArray<X509Certificate>()
    }
    val sockets = SSLContext.getInstance("TLS").apply { init(null, arrayOf(nobody), null) }.socketFactory
    Socket().use {
        it.soTimeout = PATIENCE_MS
        it.connect(InetSocketAddress(host, port), PATIENCE_MS)
        try {
            (sockets.createSocket(it, host, port, true) as SSLSocket).startHandshake()
        } catch (_: SSLException) {
            // As meant.
        }
    }
    return shown
}
