package cokacremote.host

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.net.Socket
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.KeyStoreException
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

    private var known: List<X509Certificate>? = null
    private var served: X509Certificate? = null
    private var context: SSLContext? = null

    /**
     * Issuer and root; null if there are none. The keystore says that it has no certificates also when it cannot read them,
     * but fails when it cannot read a key. A key without both of them is one that [newAuthority] did not get to finish.
     */
    private fun authority(): List<X509Certificate>? {
        if (known == null && keys.getKey(ISSUER, null) != null) {
            val stored = keys.getCertificateChain(ISSUER) ?: throw KeyStoreException("The certificates of this device cannot be read")
            known = stored.map { it as X509Certificate }.takeIf { it.size == 2 }
        }
        return known
    }

    /** What the user installs on other devices; null until the host was first shared. */
    @get:Synchronized val root: X509Certificate? get() = runCatching { authority() }.getOrNull()?.last()

    /** Those of the names for which the root is no good; none while there is no root. */
    @Synchronized fun missing(names: List<String>): List<String> {
        val issuer = runCatching { authority() }.getOrNull()?.first() ?: return emptyList()
        return names.filterNot { permits(issuer, it) }
    }

    /** Has another authority made the next time. No device trusts this host then before the user installs the new root. */
    @Synchronized fun forget() {
        keys.deleteEntry(ISSUER)
        known = null
        context = null
    }

    /** TLS as these names. An authority is made if there is none, but never in place of one that is installed elsewhere. */
    @Synchronized fun tls(now: Instant = Instant.now(), wanted: () -> List<String>): SSLContext {
        val names = wanted() // Not before it is this one's turn: they may be new, and the authority given up for them.
        val authority = authority() ?: newAuthority(names, now)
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
        val made = try {
            makeAuthority(names, newKey(ROOT, KeyProperties.DIGEST_SHA256), issuer.public, now)
        } finally {
            keys.deleteEntry(ROOT) // Before the authority counts, so that there never is one whose root still has a key.
        }
        keys.setKeyEntry(ISSUER, issuer.private, null, made.toTypedArray())
        known = made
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
