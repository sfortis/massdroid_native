package net.asksakis.massdroidv2.data.ai

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.security.InvalidKeyException
import java.security.ProviderException
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

class SecretCipherTest {

    private fun newAesKey(): SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private val secret = "sk-test-value".toByteArray()

    @Test
    fun `round trip`() {
        val key = newAesKey()
        val cipher = AesGcmCipher({ key })
        val plain = cipher.decrypt(cipher.encrypt(secret)!!)
        assertTrue(plain is Decrypted.Plain)
        assertArrayEquals(secret, (plain as Decrypted.Plain).bytes)
    }

    @Test
    fun `a blob of another key, a damaged blob and a short blob are unreadable`() {
        val key = newAesKey()
        val cipher = AesGcmCipher({ key })
        val blob = cipher.encrypt(secret)!!
        assertEquals(Decrypted.Unreadable, AesGcmCipher({ newAesKey() }).decrypt(blob))
        blob[blob.size - 1] = (blob[blob.size - 1].toInt() xor 1).toByte()
        assertEquals(Decrypted.Unreadable, cipher.decrypt(blob))
        assertEquals(Decrypted.Unreadable, cipher.decrypt(ByteArray(12)))
    }

    @Test
    fun `a key store that fails is unavailable, not unreadable`() {
        val key = newAesKey()
        val blob = AesGcmCipher({ key }).encrypt(secret)!!
        val failures = listOf<() -> SecretKey>(
            { throw ProviderException("keystore busy") },
            { throw IOException("keystore not loaded") },
            { throw InvalidKeyException("key invalidated") },
        )
        for (failure in failures) {
            assertEquals(Decrypted.Unavailable, AesGcmCipher(failure).decrypt(blob))
            assertNull(AesGcmCipher(failure).encrypt(secret))
        }
    }

    @Test
    fun `a key refused for encryption is deleted and the encryption tried once more`() {
        var key: SecretKey? = null
        var resets = 0
        val cipher = AesGcmCipher(
            key = { key ?: throw InvalidKeyException("key invalidated") },
            resetKey = {
                resets++
                key = newAesKey()
            },
        )
        val blob = cipher.encrypt(secret)
        assertEquals(1, resets)
        assertArrayEquals(secret, (cipher.decrypt(blob!!) as Decrypted.Plain).bytes)
    }

    @Test
    fun `a key that stays refused gives up after one reset`() {
        var resets = 0
        val cipher = AesGcmCipher(key = { throw InvalidKeyException("still invalid") }, resetKey = { resets++ })
        assertNull(cipher.encrypt(secret))
        assertEquals(1, resets)
    }

    @Test
    fun `only printable ascii without spaces can be sent as a key`() {
        assertTrue(isSendableApiKey("sk-proj_AbC123-xyz.~"))
        for (bad in listOf("", "sk test", "sk-te\u200Bst", "sk-κλειδί", "sk-test\n", "sk-\u00A0")) {
            assertEquals(bad, false, isSendableApiKey(bad))
        }
    }
}
