package com.scytheralpha.cutlass_android

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.net.InetAddress
import java.net.URI
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

data class AssistantConfig(
    val endpoint: String = AssistantSecurity.FREEAI_URL,
    val model: String = AssistantSecurity.FREEAI_MODEL,
    val reelSkill: Boolean = true,
)

/**
 * Security layer for Android BYOK AI providers.
 *
 * - Never embeds any API key in the APK.
 * - Encrypts the user's key with a non-exportable Android Keystore AES-256-GCM key.
 * - Refuses plaintext fallback if Keystore fails.
 * - Blocks HTTP header injection, credentialed URLs, plain HTTP, and private-network SSRF targets.
 * - Redacts active keys and common credential prefixes from errors and messages.
 */
object AssistantSecurity {
    const val PREFS_NAME = "framecut_ai_prefs"
    private const val KEY_ALIAS = "framecut_byok_aes_key"
    private const val ANDROID_KEYSTORE = "AndroidKeyStore"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val GCM_TAG_BITS = 128

    private const val PREF_ENDPOINT = "endpoint"
    private const val PREF_MODEL = "model"
    private const val PREF_REEL_SKILL = "reel_skill"
    private const val PREF_KEY_IV = "key_iv"
    private const val PREF_KEY_CT = "key_ct"

    const val FREEAI_URL = "https://www.freeai.com/api/v1/chat/completions"
    const val FREEAI_MODEL = "auto/coding:free"
    const val OPENROUTER_URL = "https://openrouter.ai/api/v1/chat/completions"
    const val OPENROUTER_MODEL = "meta-llama/llama-3.3-70b-instruct:free"
    const val OPENAI_URL = "https://api.openai.com/v1/chat/completions"
    const val OPENAI_MODEL = "gpt-4o-mini"

    private const val MAX_KEY_LENGTH = 512
    private val SECRET_PREFIXES = listOf("fai_", "sk-", "gsk_", "AIza", "Bearer ")

    fun isFreeAiEndpoint(url: String): Boolean = url.contains("freeai.com", ignoreCase = true)

    /** Returns a user-facing error message, or null when the key is safe to use. */
    fun validateKey(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) {
            return "Paste your API key first."
        }
        if (trimmed.length > MAX_KEY_LENGTH) {
            return "API key is too long (max $MAX_KEY_LENGTH characters)."
        }
        if (trimmed.any { it.isISOControl() || it.isWhitespace() }) {
            return "API key contains whitespace or control characters. Copy only the key token."
        }
        return null
    }

    /** Returns a user-facing error message, or null when the endpoint URL is safe to use. */
    fun validateEndpoint(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) {
            return "Enter an HTTPS chat completions URL."
        }
        if (trimmed.any { it.isISOControl() || it.isWhitespace() }) {
            return "Endpoint URL contains whitespace or control characters."
        }
        if (!trimmed.startsWith("https://", ignoreCase = true)) {
            return "Endpoint URL must use https://."
        }
        if (trimmed.contains('@')) {
            return "Endpoint URL must not contain embedded credentials (@)."
        }
        val uri = runCatching { URI(trimmed) }.getOrNull()
            ?: return "Endpoint URL is not valid."
        val host = uri.host?.lowercase()
            ?: return "Endpoint URL is missing a host."
        if (host == "localhost" || host.endsWith(".local") || host.endsWith(".internal")) {
            return "Local/internal hosts are blocked for cloud keys."
        }
        if (isIpLiteral(host)) {
            val addr = runCatching { InetAddress.getByName(host) }.getOrNull()
            if (addr != null && (addr.isLoopbackAddress || addr.isLinkLocalAddress || addr.isSiteLocalAddress || addr.isAnyLocalAddress)) {
                return "Private IP addresses are blocked for cloud keys."
            }
        }
        return null
    }

    private fun isIpLiteral(host: String): Boolean {
        val clean = host.trim('[', ']')
        if (clean.contains(':')) return true
        return clean.all { it.isDigit() || it == '.' }
    }

    /** Scrubs `activeKey` and known secret token prefixes from error text or logs. */
    fun redactSecrets(text: String, activeKey: String): String {
        var cleaned = if (activeKey.isNotEmpty()) {
            text.replace(activeKey, "[REDACTED]")
        } else {
            text
        }
        for (prefix in SECRET_PREFIXES) {
            val out = StringBuilder(cleaned.length)
            var index = 0
            while (index < cleaned.length) {
                val found = cleaned.indexOf(prefix, index)
                if (found < 0) {
                    out.append(cleaned, index, cleaned.length)
                    break
                }
                out.append(cleaned, index, found)
                out.append(prefix)
                out.append("[REDACTED]")
                var end = found + prefix.length
                while (end < cleaned.length && !isSecretDelimiter(cleaned[end])) {
                    end++
                }
                index = end
            }
            cleaned = out.toString()
        }
        return cleaned
    }

    private fun isSecretDelimiter(c: Char): Boolean =
        c.isWhitespace() || c == '"' || c == '\'' || c == ',' || c == ';' || c == ')' || c == '}' || c == ']' || c == ':'

    class Store(context: Context) {
        private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

        fun loadConfig(): AssistantConfig = AssistantConfig(
            endpoint = prefs.getString(PREF_ENDPOINT, FREEAI_URL) ?: FREEAI_URL,
            model = prefs.getString(PREF_MODEL, FREEAI_MODEL) ?: FREEAI_MODEL,
            reelSkill = prefs.getBoolean(PREF_REEL_SKILL, true),
        )

        fun saveConfig(config: AssistantConfig): String? {
            val urlErr = validateEndpoint(config.endpoint)
            if (urlErr != null) return urlErr
            val modelName = config.model.trim()
            if (modelName.isEmpty()) return "Enter a model ID."
            prefs.edit()
                .putString(PREF_ENDPOINT, config.endpoint.trim())
                .putString(PREF_MODEL, modelName)
                .putBoolean(PREF_REEL_SKILL, config.reelSkill)
                .apply()
            return null
        }

        fun hasKey(): Boolean =
            !prefs.getString(PREF_KEY_IV, null).isNullOrEmpty() &&
                !prefs.getString(PREF_KEY_CT, null).isNullOrEmpty()

        fun loadKey(): String? {
            val ivB64 = prefs.getString(PREF_KEY_IV, null) ?: return null
            val ctB64 = prefs.getString(PREF_KEY_CT, null) ?: return null
            return runCatching {
                val iv = Base64.decode(ivB64, Base64.NO_WRAP)
                val ct = Base64.decode(ctB64, Base64.NO_WRAP)
                val cipher = Cipher.getInstance(TRANSFORMATION)
                cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(GCM_TAG_BITS, iv))
                String(cipher.doFinal(ct), StandardCharsets.UTF_8)
            }.getOrNull()
        }

        /** Encrypts and persists `rawKey`; returns an error string or null on success. */
        fun saveKey(rawKey: String): String? {
            val err = validateKey(rawKey)
            if (err != null) return err
            val clean = rawKey.trim()
            return runCatching {
                val cipher = Cipher.getInstance(TRANSFORMATION)
                cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
                val iv = cipher.iv
                val ct = cipher.doFinal(clean.toByteArray(StandardCharsets.UTF_8))
                prefs.edit()
                    .putString(PREF_KEY_IV, Base64.encodeToString(iv, Base64.NO_WRAP))
                    .putString(PREF_KEY_CT, Base64.encodeToString(ct, Base64.NO_WRAP))
                    .apply()
                null
            }.getOrElse { exc ->
                "Could not encrypt key in Android Keystore: ${exc.message ?: "unknown error"}"
            }
        }

        fun clearKey() {
            prefs.edit()
                .remove(PREF_KEY_IV)
                .remove(PREF_KEY_CT)
                .apply()
        }

        private fun getOrCreateKey(): SecretKey {
            val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            val existing = ks.getKey(KEY_ALIAS, null)
            if (existing is SecretKey) return existing
            val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
            val spec = KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
            generator.init(spec)
            return generator.generateKey()
        }
    }
}
