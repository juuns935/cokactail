package cokacremote.viewer

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.ProviderException
import java.security.UnrecoverableKeyException
import java.util.Base64
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * The passwords of hosts, each kept for the one origin it was accepted by. They are encrypted with
 * a key in the Android Keystore that works once for each time the user confirms with a fingerprint
 * or the screen lock. Without a screen lock there is no such key, so nothing can be saved.
 */
internal class SavedPasswords(context: Context) {
    private val entries = context.getSharedPreferences("passwords", Context.MODE_PRIVATE)
    private val keys = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    fun has(origin: String): Boolean = entries.contains(origin)

    fun forget(origin: String) = entries.edit().remove(origin).apply()

    fun keepOnly(origins: List<String>) = (entries.all.keys - origins.toSet()).forEach(::forget)

    fun clear() {
        entries.edit().clear().apply()
        keys.deleteEntry(KEY)
    }

    /** What the user has to confirm before [save]; null if this tablet cannot protect a password. */
    fun cipherToSave(): Cipher? = attempt {
        Cipher.getInstance(AES).apply { init(Cipher.ENCRYPT_MODE, key() ?: newKey()) }
    }

    fun save(origin: String, password: String, confirmed: Cipher) {
        attempt {
            confirmed.updateAAD(origin.toByteArray())
            val entry = confirmed.iv + confirmed.doFinal(password.toByteArray())
            entries.edit().putString(origin, Base64.getEncoder().encodeToString(entry)).apply()
        }
    }

    /** What the user has to confirm before [read]; null if there is nothing to read. */
    fun cipherToRead(origin: String): Cipher? {
        val entry = entry(origin) ?: return null
        return attempt {
            val key = key() ?: throw KeyPermanentlyInvalidatedException()
            Cipher.getInstance(AES).apply { init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, entry, 0, IV_BYTES)) }
        }
    }

    fun read(origin: String, confirmed: Cipher): String? {
        val entry = entry(origin) ?: return null
        return attempt {
            confirmed.updateAAD(origin.toByteArray())
            try {
                confirmed.doFinal(entry, IV_BYTES, entry.size - IV_BYTES).decodeToString()
            } catch (_: AEADBadTagException) {
                // Not what was saved for this host.
                forget(origin)
                null
            }
        }
    }

    private fun entry(origin: String): ByteArray? = entries.getString(origin, null)?.let(Base64.getDecoder()::decode)

    /** Null if the Keystore refuses. */
    private fun <T> attempt(run: () -> T): T? = try {
        run()
    } catch (refusal: GeneralSecurityException) {
        // Taking the screen lock off destroys the key. What it encrypted can never be read again.
        if (refusal is KeyPermanentlyInvalidatedException || refusal is UnrecoverableKeyException) clear()
        null
    } catch (_: ProviderException) {
        null
    }

    private fun key(): SecretKey? = keys.getKey(KEY, null) as SecretKey?

    private fun newKey(): SecretKey = KeyGenerator.getInstance("AES", "AndroidKeyStore").run {
        init(
            KeyGenParameterSpec.Builder(KEY, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setUserAuthenticationRequired(true)
                .setUserAuthenticationParameters(0, KeyProperties.AUTH_BIOMETRIC_STRONG or KeyProperties.AUTH_DEVICE_CREDENTIAL)
                .build(),
        )
        generateKey()
    }

    private companion object {
        const val KEY = "passwords"
        const val AES = "AES/GCM/NoPadding"
        const val IV_BYTES = 12
        const val TAG_BITS = 128
    }
}
