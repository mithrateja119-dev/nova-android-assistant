package com.skyagent.settings

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Direct Android Keystore AES-256-GCM credential store with isolated per-provider slots.
 * Encrypts user-provided API keys in hardware/OS-backed Keystore and persists only
 * Base64-encoded IV and ciphertext in app-private SharedPreferences.
 * Never logs key material.
 */
class KeystoreCredentialStore(
    context: Context
) : CredentialStore {

    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    override fun saveApiKey(apiKey: String): Result<Unit> =
        saveApiKeyForProvider(CloudProvider.NVIDIA_NIM.name, apiKey)

    override fun loadApiKey(): String? =
        loadApiKeyForProvider(CloudProvider.NVIDIA_NIM.name)

    override fun clearApiKey(): Result<Unit> =
        clearApiKeyForProvider(CloudProvider.NVIDIA_NIM.name)

    override fun hasApiKey(): Boolean =
        hasApiKeyForProvider(CloudProvider.NVIDIA_NIM.name)

    override fun saveApiKeyForProvider(providerId: String, apiKey: String): Result<Unit> = runCatching {
        val cleanedId = sanitizeProviderId(providerId)
        val cleaned = apiKey.trim()
        require(cleaned.isNotEmpty()) { "API key must not be blank." }
        val secretKey = getOrCreateKey()
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, secretKey)
        val iv = cipher.iv
        val ciphertext = cipher.doFinal(cleaned.toByteArray(Charsets.UTF_8))

        prefs.edit()
            .putString(ivKey(cleanedId), Base64.encodeToString(iv, Base64.NO_WRAP))
            .putString(ctKey(cleanedId), Base64.encodeToString(ciphertext, Base64.NO_WRAP))
            .apply()
    }

    override fun loadApiKeyForProvider(providerId: String): String? = runCatching {
        val cleanedId = sanitizeProviderId(providerId)
        val ivB64 = prefs.getString(ivKey(cleanedId), null)
            ?: if (cleanedId == CloudProvider.NVIDIA_NIM.name) prefs.getString(KEY_LEGACY_IV, null) else null
            ?: return null
        val ctB64 = prefs.getString(ctKey(cleanedId), null)
            ?: if (cleanedId == CloudProvider.NVIDIA_NIM.name) prefs.getString(KEY_LEGACY_CT, null) else null
            ?: return null
        val iv = Base64.decode(ivB64, Base64.NO_WRAP)
        val ct = Base64.decode(ctB64, Base64.NO_WRAP)
        val secretKey = getOrCreateKey()
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(GCM_TAG_BITS, iv))
        val plaintext = cipher.doFinal(ct)
        String(plaintext, Charsets.UTF_8).takeIf { it.isNotBlank() }
    }.getOrNull()

    override fun clearApiKeyForProvider(providerId: String): Result<Unit> = runCatching {
        val cleanedId = sanitizeProviderId(providerId)
        val editor = prefs.edit()
            .remove(ivKey(cleanedId))
            .remove(ctKey(cleanedId))
        if (cleanedId == CloudProvider.NVIDIA_NIM.name) {
            editor.remove(KEY_LEGACY_IV).remove(KEY_LEGACY_CT)
        }
        editor.apply()
    }

    override fun hasApiKeyForProvider(providerId: String): Boolean {
        val cleanedId = sanitizeProviderId(providerId)
        val hasScoped = !prefs.getString(ctKey(cleanedId), null).isNullOrBlank() &&
            !prefs.getString(ivKey(cleanedId), null).isNullOrBlank()
        if (hasScoped) return true
        return cleanedId == CloudProvider.NVIDIA_NIM.name &&
            !prefs.getString(KEY_LEGACY_CT, null).isNullOrBlank() &&
            !prefs.getString(KEY_LEGACY_IV, null).isNullOrBlank()
    }

    private fun sanitizeProviderId(raw: String): String {
        val trimmed = raw.trim()
        require(trimmed.isNotEmpty()) { "providerId must not be blank." }
        return trimmed.replace(Regex("[^A-Za-z0-9_]"), "_")
    }

    private fun ivKey(providerId: String) = "api_key_iv_$providerId"
    private fun ctKey(providerId: String) = "api_key_ct_$providerId"

    private fun getOrCreateKey(): SecretKey {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = ks.getKey(KEY_ALIAS, null) as? SecretKey
        if (existing != null) return existing

        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        generator.init(spec)
        return generator.generateKey()
    }

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "nova_cloud_llm_api_key"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_TAG_BITS = 128
        private const val PREFS_NAME = "nova_encrypted_credentials"
        private const val KEY_LEGACY_IV = "api_key_iv"
        private const val KEY_LEGACY_CT = "api_key_ct"
    }
}
