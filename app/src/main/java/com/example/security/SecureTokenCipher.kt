package com.example.security

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Hardware-backed AES-256-GCM token cipher using Android Keystore (`RMPOS_CLOUD_TOKEN_KEY`)
 * to ensure JWT access & refresh tokens are NEVER stored in plaintext on disk.
 *
 * In local JVM/Robolectric unit tests where the `AndroidKeyStore` JCA provider is absent,
 * derives a process-scoped 256-bit AES-GCM key so encryption format (`enc_v1:<iv>:<ct>`)
 * and non-plaintext storage invariants are exercised end-to-end.
 */
object SecureTokenCipher {
    private const val ANDROID_KEYSTORE = "AndroidKeyStore"
    private const val KEY_ALIAS = "RMPOS_CLOUD_TOKEN_KEY"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val GCM_TAG_BITS = 128
    private const val IV_BYTES = 12
    const val ENCRYPTED_PREFIX = "enc_v1:"

    @Synchronized
    fun encrypt(context: Context, plaintext: String): String {
        if (plaintext.isBlank()) return ""
        val key = getOrCreateKey(context)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        val isAndroidKeyStore = key.javaClass.name.contains("AndroidKeyStore", ignoreCase = true)
        val iv: ByteArray
        if (isAndroidKeyStore) {
            cipher.init(Cipher.ENCRYPT_MODE, key)
            iv = cipher.iv
        } else {
            iv = ByteArray(IV_BYTES).also { SecureRandom().nextBytes(it) }
            cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
        }
        val ciphertext = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
        val ivB64 = Base64.encodeToString(iv, Base64.NO_WRAP)
        val ctB64 = Base64.encodeToString(ciphertext, Base64.NO_WRAP)
        return "$ENCRYPTED_PREFIX$ivB64:$ctB64"
    }

    @Synchronized
    fun decrypt(context: Context, stored: String?): String {
        if (stored.isNullOrBlank()) return ""
        if (!stored.startsWith(ENCRYPTED_PREFIX)) {
            // Legacy pre-hardening plaintext fallback (caller will re-encrypt on next save)
            return stored
        }
        val parts = stored.removePrefix(ENCRYPTED_PREFIX).split(":")
        if (parts.size != 2) return ""
        return try {
            val iv = Base64.decode(parts[0], Base64.NO_WRAP)
            val ciphertext = Base64.decode(parts[1], Base64.NO_WRAP)
            val key = getOrCreateKey(context)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
            String(cipher.doFinal(ciphertext), Charsets.UTF_8)
        } catch (_: Throwable) {
            ""
        }
    }

    fun isEncryptedFormat(stored: String?): Boolean {
        if (stored.isNullOrBlank()) return false
        return stored.startsWith(ENCRYPTED_PREFIX) && stored.removePrefix(ENCRYPTED_PREFIX).split(":").size == 2
    }

    private fun getOrCreateKey(context: Context): SecretKey {
        val keystoreKey = runCatching {
            val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            if (!ks.containsAlias(KEY_ALIAS)) {
                val keyGen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
                val spec = KeyGenParameterSpec.Builder(
                    KEY_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build()
                keyGen.init(spec)
                keyGen.generateKey()
            }
            (ks.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.secretKey
        }.getOrNull()

        if (keystoreKey != null) return keystoreKey

        // Strictly limited to JVM/Robolectric test runtime where AndroidKeyStore provider is unavailable
        if (SecurityRuntimeConfig.isJvmTestMode()) {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest("rmpos-test-token-key:${context.packageName}".toByteArray(Charsets.UTF_8))
            return SecretKeySpec(digest, "AES")
        }

        throw IllegalStateException("AndroidKeyStore unavailable: refusing to store cloud auth tokens insecurely.")
    }
}
