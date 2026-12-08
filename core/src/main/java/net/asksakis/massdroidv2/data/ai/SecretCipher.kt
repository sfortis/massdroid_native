package net.asksakis.massdroidv2.data.ai

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.InvalidKeyException
import java.security.KeyStore
import java.security.ProviderException
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** What reading an encrypted blob gave. */
sealed interface Decrypted {
    class Plain(val bytes: ByteArray) : Decrypted

    /** The blob can never be read: it is damaged, or the key that wrote it no longer exists. */
    data object Unreadable : Decrypted

    /** The key store failed this time. The blob may be readable on a later call, so it must be kept. */
    data object Unavailable : Decrypted
}

/** Encrypts a small secret for storage. Both calls block, so they are not for the main thread. */
interface SecretCipher {
    /** The blob, or null when the key cannot be used. */
    fun encrypt(plain: ByteArray): ByteArray?
    fun decrypt(blob: ByteArray): Decrypted
}

/**
 * AES-256-GCM. The blob is the 12-byte IV followed by the ciphertext and its tag. The cipher
 * picks the IV, which a Keystore key requires. [key] is asked for on every call, so a key that
 * was lost (a restore onto another device, cleared credentials) is created again on the next
 * call, and a blob of the lost key then fails its tag check and reads as [Decrypted.Unreadable].
 *
 * [resetKey] deletes the stored key. It runs when the key store refuses the key for encryption,
 * which Android does for a key it has invalidated; the encryption is then tried once more with
 * a new key.
 */
class AesGcmCipher(
    private val key: () -> SecretKey,
    private val resetKey: () -> Unit = {},
) : SecretCipher {

    override fun encrypt(plain: ByteArray): ByteArray? =
        try {
            guarded { encryptWith(key(), plain) }
        } catch (_: InvalidKeyException) {
            try {
                guarded {
                    resetKey()
                    encryptWith(key(), plain)
                }
            } catch (_: InvalidKeyException) {
                null
            }
        }

    override fun decrypt(blob: ByteArray): Decrypted {
        if (blob.size <= IV_BYTES) return Decrypted.Unreadable
        return try {
            val spec = GCMParameterSpec(TAG_BITS, blob, 0, IV_BYTES)
            val cipher = Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.DECRYPT_MODE, key(), spec) }
            Decrypted.Plain(cipher.doFinal(blob, IV_BYTES, blob.size - IV_BYTES))
        } catch (_: AEADBadTagException) {
            Decrypted.Unreadable
        } catch (_: GeneralSecurityException) {
            Decrypted.Unavailable
        } catch (_: ProviderException) {
            Decrypted.Unavailable
        } catch (_: IOException) {
            Decrypted.Unavailable
        }
    }

    private fun encryptWith(secretKey: SecretKey, plain: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.ENCRYPT_MODE, secretKey) }
        return cipher.iv + cipher.doFinal(plain)
    }

    /**
     * Null for a key store failure. [InvalidKeyException] is passed on, because the caller answers
     * it with a new key. The Keystore reports some failures as [ProviderException], and loading
     * it can fail with [IOException].
     */
    private inline fun guarded(block: () -> ByteArray): ByteArray? = try {
        block()
    } catch (e: InvalidKeyException) {
        throw e
    } catch (_: GeneralSecurityException) {
        null
    } catch (_: ProviderException) {
        null
    } catch (_: IOException) {
        null
    }

    private companion object {
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val IV_BYTES = 12
        const val TAG_BITS = 128
    }
}

/**
 * The AES key of [alias] in the Android Keystore, created on first use. The key material never
 * leaves the Keystore and is not part of any backup.
 */
fun androidKeystoreAesKey(alias: String): SecretKey {
    val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
    (keyStore.getKey(alias, null) as? SecretKey)?.let { return it }
    val spec = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
        .setKeySize(KEY_BITS)
        .build()
    return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE).apply { init(spec) }.generateKey()
}

/** Deletes the key of [alias] from the Android Keystore. Everything it encrypted becomes unreadable. */
fun deleteAndroidKeystoreKey(alias: String) {
    KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }.deleteEntry(alias)
}

private const val ANDROID_KEYSTORE = "AndroidKeyStore"
private const val KEY_BITS = 256
