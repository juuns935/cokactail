package cokacremote.host

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.net.Socket
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.Principal
import java.security.PrivateKey
import java.security.cert.X509Certificate
import java.time.Instant
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.X509ExtendedKeyManager

private const val SERVER = "host"
private const val ISSUER = "authority"
private const val ROOT = "root"

/**
 * The keys of this host, which cannot leave Android's keystore, each with its certificates. The
 * user installs the [root] on other devices, once. What the server shows there is renewed every
 * year, always from the same authority.
 */
internal object Identity {
    private val keys = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    /** Issuer and root, once made. Where that was cut short there is only what Android itself gives a new key. */
    private var authority = keys.getCertificateChain(ISSUER)?.map { it as X509Certificate }?.takeIf { it.size == 2 }
    private var served: X509Certificate? = null
    private var context: SSLContext? = null

    /** What the user installs on other devices; null until the host was first shared. */
    @get:Synchronized val root: X509Certificate? get() = authority?.last()

    /** Those of the names for which the root is no good, as [forget] would change; none while there is no root. */
    @Synchronized fun missing(names: List<String>, now: Instant = Instant.now()): List<String> {
        val issuer = authority?.first() ?: return emptyList()
        return if (isCurrent(issuer, now)) names.filterNot { permits(issuer, it) } else names
    }

    /** Has another authority made the next time. No device trusts this host then before the user installs the new root. */
    @Synchronized fun forget() {
        keys.deleteEntry(ISSUER)
        authority = null
        context = null
    }

    /** TLS as these names. An authority is made if there is none, but never in place of one that is installed elsewhere. */
    @Synchronized fun tls(names: List<String>, now: Instant = Instant.now()): SSLContext {
        val authority = authority ?: newAuthority(names, now)
        val issuer = authority.first()
        // One name too many, and other devices refuse the certificate for all of them.
        val allowed = names.filter { permits(issuer, it) }.ifEmpty { names }
        context?.let { if (serves(served!!, issuer, allowed, now)) return it }
        if (!keys.containsAlias(SERVER)) newKey(SERVER, KeyProperties.DIGEST_NONE) // TLS hands over what it has hashed itself.
        val key = keys.getKey(SERVER, null) as PrivateKey
        val before = keys.getCertificate(SERVER) as X509Certificate
        val current = if (serves(before, issuer, allowed, now)) before else
            issue(allowed, before.publicKey, issuer, keys.getKey(ISSUER, null) as PrivateKey, now).also { keys.setKeyEntry(SERVER, key, null, arrayOf(it)) }
        served = current
        val shown = arrayOf(current) + authority // With the root, for the viewer app to show its fingerprint.
        return SSLContext.getInstance("TLS").apply { init(arrayOf(OneKey(key, shown)), null, null) }.also { context = it }
    }

    private fun newAuthority(names: List<String>, now: Instant): List<X509Certificate> {
        val issuer = newKey(ISSUER, KeyProperties.DIGEST_SHA256)
        val made = makeAuthority(names, newKey(ROOT, KeyProperties.DIGEST_SHA256), issuer.public, now)
        // First of all: once the authority counts, the key of its root is gone for good.
        keys.deleteEntry(ROOT)
        keys.setKeyEntry(ISSUER, issuer.private, null, made.toTypedArray())
        authority = made
        return made
    }

    private fun newKey(alias: String, digest: String): KeyPair =
        KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore").run {
            initialize(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN).setDigests(digest).build())
            generateKeyPair()
        }
}

private class OneKey(private val key: PrivateKey, private val shown: Array<X509Certificate>) : X509ExtendedKeyManager() {
    private fun alias(type: String?) = if (type == "EC") SERVER else null

    override fun chooseServerAlias(type: String?, issuers: Array<Principal>?, socket: Socket?) = alias(type)
    override fun chooseEngineServerAlias(type: String?, issuers: Array<Principal>?, engine: SSLEngine?) = alias(type)
    override fun getServerAliases(type: String?, issuers: Array<Principal>?) = alias(type)?.let { arrayOf(it) }
    override fun getCertificateChain(alias: String?) = shown
    override fun getPrivateKey(alias: String?) = key
    override fun getClientAliases(type: String?, issuers: Array<Principal>?): Array<String>? = null
    override fun chooseClientAlias(types: Array<String>?, issuers: Array<Principal>?, socket: Socket?): String? = null
}
