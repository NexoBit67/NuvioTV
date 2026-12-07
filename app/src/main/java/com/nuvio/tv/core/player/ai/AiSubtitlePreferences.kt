package com.nuvio.tv.core.player.ai

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

data class AiSubtitleSettings(
    val enabled: Boolean = false,
    val provider: AiProvider = AiProvider.GEMINI,
    val modelId: String = AiSubtitleModels.defaultModelFor(AiProvider.GEMINI),
    val customBaseUrl: String = "",
    val targetLanguage: String = AiSubtitleModels.AUTO_LANGUAGE,
    val mode: AiTranslationMode = AiTranslationMode.FULL,
    /** Providers that currently have a saved key (the keys themselves are never exposed here). */
    val providersWithKey: Set<AiProvider> = emptySet(),
) {
    val hasKeyForProvider: Boolean get() = provider in providersWithKey
    val isReady: Boolean get() = enabled && provider in providersWithKey && modelId.isNotBlank() &&
        (provider != AiProvider.CUSTOM || customBaseUrl.isNotBlank())
}

/**
 * Device-local AI subtitle settings.
 *
 * Stored in a standalone SharedPreferences file that is not part of profile DataStores or
 * cloud sync, so API keys never leave the TV and survive Nuvio account sign-out. API keys are
 * encrypted with an Android Keystore AES-256-GCM key.
 */
object AiSubtitlePreferences {
    private const val TAG = "AiSubtitlePrefs"
    private const val PREFS_NAME = "nuvio_tv_ai_subtitles"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_PROVIDER = "provider"
    private const val KEY_MODEL_PREFIX = "model_"
    private const val KEY_CUSTOM_BASE_URL = "custom_base_url"
    private const val KEY_TARGET_LANGUAGE = "target_language"
    private const val KEY_MODE = "mode"
    private const val KEY_API_KEY_PREFIX = "api_key_enc_"

    private val lock = Any()
    @Volatile private var initialized = false
    private val _settings = MutableStateFlow(AiSubtitleSettings())
    val settings: StateFlow<AiSubtitleSettings> = _settings.asStateFlow()

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun ensureLoaded(context: Context) {
        if (initialized) return
        synchronized(lock) {
            if (initialized) return
            _settings.value = read(context)
            initialized = true
        }
    }

    fun current(context: Context): AiSubtitleSettings {
        ensureLoaded(context)
        return _settings.value
    }

    private fun read(context: Context): AiSubtitleSettings {
        val p = prefs(context)
        val provider = AiProvider.fromId(p.getString(KEY_PROVIDER, null))
        val withKey = AiProvider.entries.filter { p.contains(KEY_API_KEY_PREFIX + it.id) }.toSet()
        return AiSubtitleSettings(
            enabled = p.getBoolean(KEY_ENABLED, false),
            provider = provider,
            modelId = p.getString(KEY_MODEL_PREFIX + provider.id, null)
                ?: AiSubtitleModels.defaultModelFor(provider),
            customBaseUrl = p.getString(KEY_CUSTOM_BASE_URL, "").orEmpty(),
            targetLanguage = p.getString(KEY_TARGET_LANGUAGE, AiSubtitleModels.AUTO_LANGUAGE)
                ?: AiSubtitleModels.AUTO_LANGUAGE,
            mode = AiTranslationMode.fromId(p.getString(KEY_MODE, null)),
            providersWithKey = withKey,
        )
    }

    private fun reload(context: Context) {
        _settings.value = read(context)
    }

    fun setEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_ENABLED, enabled).apply()
        reload(context)
    }

    fun setProvider(context: Context, provider: AiProvider) {
        prefs(context).edit().putString(KEY_PROVIDER, provider.id).apply()
        reload(context)
    }

    fun setModel(context: Context, modelId: String) {
        val provider = current(context).provider
        prefs(context).edit().putString(KEY_MODEL_PREFIX + provider.id, modelId.trim()).apply()
        reload(context)
    }

    fun setCustomBaseUrl(context: Context, url: String) {
        prefs(context).edit().putString(KEY_CUSTOM_BASE_URL, url.trim().trimEnd('/')).apply()
        reload(context)
    }

    fun setTargetLanguage(context: Context, code: String) {
        prefs(context).edit().putString(KEY_TARGET_LANGUAGE, code).apply()
        reload(context)
    }

    fun setMode(context: Context, mode: AiTranslationMode) {
        prefs(context).edit().putString(KEY_MODE, mode.id).apply()
        reload(context)
    }

    fun setApiKey(context: Context, provider: AiProvider, apiKey: String?) {
        val editor = prefs(context).edit()
        val trimmed = apiKey?.trim().orEmpty()
        if (trimmed.isEmpty()) {
            editor.remove(KEY_API_KEY_PREFIX + provider.id)
        } else {
            val encrypted = AiKeystoreCrypto.encrypt(trimmed)
            if (encrypted == null) {
                Log.w(TAG, "Unable to encrypt API key; not saving")
                return
            }
            editor.putString(KEY_API_KEY_PREFIX + provider.id, encrypted)
        }
        editor.apply()
        reload(context)
    }

    fun getApiKey(context: Context, provider: AiProvider): String? {
        val stored = prefs(context).getString(KEY_API_KEY_PREFIX + provider.id, null) ?: return null
        return AiKeystoreCrypto.decrypt(stored)
    }

    /** Applies a configuration submitted from the phone pairing page. */
    fun applyRemoteConfig(
        context: Context,
        provider: AiProvider,
        apiKey: String?,
        modelId: String?,
        customBaseUrl: String?,
        mode: AiTranslationMode?,
        targetLanguage: String?,
    ) {
        setProvider(context, provider)
        if (!apiKey.isNullOrBlank()) setApiKey(context, provider, apiKey)
        if (!modelId.isNullOrBlank()) setModel(context, modelId)
        if (provider == AiProvider.CUSTOM && !customBaseUrl.isNullOrBlank()) setCustomBaseUrl(context, customBaseUrl)
        if (mode != null) setMode(context, mode)
        if (!targetLanguage.isNullOrBlank()) setTargetLanguage(context, targetLanguage)
        setEnabled(context, true)
    }

    fun baseUrlFor(settings: AiSubtitleSettings): String =
        if (settings.provider == AiProvider.CUSTOM) settings.customBaseUrl else settings.provider.defaultBaseUrl

    fun maskKey(key: String?): String {
        if (key.isNullOrBlank()) return ""
        return if (key.length <= 8) "••••" else key.take(4) + "••••" + key.takeLast(4)
    }
}

/** AES-256-GCM using a non-exportable Android Keystore key. */
internal object AiKeystoreCrypto {
    private const val ANDROID_KEYSTORE = "AndroidKeyStore"
    private const val KEY_ALIAS = "nuvio_ai_subtitle_master_key"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val IV_SIZE = 12

    private fun getOrCreateKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (keyStore.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return generator.generateKey()
    }

    fun encrypt(plain: String): String? = runCatching {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val iv = cipher.iv
        val encrypted = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        Base64.encodeToString(iv + encrypted, Base64.NO_WRAP)
    }.onFailure { Log.w("AiKeystoreCrypto", "encrypt failed: ${it.message}") }.getOrNull()

    fun decrypt(encoded: String): String? = runCatching {
        val bytes = Base64.decode(encoded, Base64.NO_WRAP)
        val iv = bytes.copyOfRange(0, IV_SIZE)
        val payload = bytes.copyOfRange(IV_SIZE, bytes.size)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(128, iv))
        String(cipher.doFinal(payload), Charsets.UTF_8)
    }.onFailure { Log.w("AiKeystoreCrypto", "decrypt failed: ${it.message}") }.getOrNull()
}
