package dev.anywhere.app.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Hardware-backed Android Keystore AES-256-GCM encrypted file vault for SSH credentials & device keys.
 * Zero deprecated alpha crypto dependencies; API 29+ native.
 */
class KeystoreVault(context: Context) {
    private val vaultDir = File(context.filesDir, "vault").apply { mkdirs() }

    private fun getOrCreateKey(): SecretKey {
        val ks = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        (ks.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }

        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        gen.init(spec)
        return gen.generateKey()
    }

    fun writeEncrypted(name: String, plaintext: String) {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val iv = cipher.iv
        val ciphertext = cipher.doFinal(plaintext.toByteArray(StandardCharsets.UTF_8))

        val out = ByteArray(1 + iv.size + ciphertext.size)
        out[0] = iv.size.toByte()
        System.arraycopy(iv, 0, out, 1, iv.size)
        System.arraycopy(ciphertext, 0, out, 1 + iv.size, ciphertext.size)

        val tmp = File(vaultDir, "$name.tmp")
        val target = File(vaultDir, name)
        tmp.writeBytes(out)
        if (!tmp.renameTo(target)) {
            target.writeBytes(out)
            tmp.delete()
        }
    }

    fun readEncrypted(name: String): String? {
        val file = File(vaultDir, name)
        if (!file.exists()) return null
        return runCatching {
            val raw = file.readBytes()
            if (raw.size < 14) return null
            val ivLen = raw[0].toInt() and 0xFF
            if (raw.size <= 1 + ivLen) return null
            val iv = raw.copyOfRange(1, 1 + ivLen)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(128, iv))
            val plain = cipher.doFinal(raw, 1 + ivLen, raw.size - 1 - ivLen)
            String(plain, StandardCharsets.UTF_8)
        }.getOrNull()
    }

    companion object {
        private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
        private const val KEY_ALIAS = "anywhere_vault_aes256_v1"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
    }
}
