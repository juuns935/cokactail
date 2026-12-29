package cokacremote.host

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.net.Socket
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.KeyStoreException
import java.security.MessageDigest
import java.security.Principal
import java.security.PrivateKey
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.time.Instant
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.X509ExtendedKeyManager

private const val ALIAS = "host"

/** The key of this host, which cannot leave Android's keystore, and its current certificate. */
internal class Identity(private val file: File) {
    private var certificate: X509Certificate? = null
    private var context: SSLContext? = null

    /** TLS as these names. The certificate is made again when it is time, always for the same key. */
    @Synchronized fun tls(names: List<String>): SSLContext {
        val now = Instant.now()
        context?.let { if (serves(certificate!!, names, now)) return it }
        val keys = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        // Whoever has accepted this key would not accept another. So one is made only if there is none: the
        // keystore fails here if it cannot read the one there is, where containsAlias() says that there is none.
        if (keys.getKey(ALIAS, null) == null) makeKey()
        val key = keys.getKey(ALIAS, null) as PrivateKey
        val public = keys.getCertificate(ALIAS)?.publicKey ?: throw KeyStoreException("The key of this device cannot be read")
        val current = runCatching { file.inputStream().use { CertificateFactory.getInstance("X.509").generateCertificate(it) as X509Certificate } }
            .getOrNull()?.takeIf { it.publicKey == public && serves(it, names, now) }
            ?: selfSigned(public, key, names, now).also { file.writeBytes(it.encoded) }
        certificate = current
        return SSLContext.getInstance("TLS").apply { init(arrayOf(OneKey(key, current)), null, null) }.also { context = it }
    }

    /** What a browser shows for the certificate, to compare the two. */
    @get:Synchronized val fingerprint: String?
        get() = certificate?.let { MessageDigest.getInstance("SHA-256").digest(it.encoded).joinToString(":") { byte -> "%02X".format(byte) } }

    private fun makeKey() {
        KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore").run {
            // TLS hands over what it has hashed itself, which is "none" here.
            initialize(
                KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN)
                    .setDigests(KeyProperties.DIGEST_NONE, KeyProperties.DIGEST_SHA256)
                    .build(),
            )
            generateKeyPair()
        }
    }
}

private class OneKey(private val key: PrivateKey, private val certificate: X509Certificate) : X509ExtendedKeyManager() {
    private fun alias(type: String?) = if (type == "EC") ALIAS else null

    override fun chooseServerAlias(type: String?, issuers: Array<Principal>?, socket: Socket?) = alias(type)
    override fun chooseEngineServerAlias(type: String?, issuers: Array<Principal>?, engine: SSLEngine?) = alias(type)
    override fun getServerAliases(type: String?, issuers: Array<Principal>?) = alias(type)?.let { arrayOf(it) }
    override fun getCertificateChain(alias: String?) = arrayOf(certificate)
    override fun getPrivateKey(alias: String?) = key
    override fun getClientAliases(type: String?, issuers: Array<Principal>?): Array<String>? = null
    override fun chooseClientAlias(types: Array<String>?, issuers: Array<Principal>?, socket: Socket?): String? = null
}
