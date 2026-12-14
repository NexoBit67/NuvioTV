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
    val cloudUploadEnabled: Boolean = true,
    val jevRecommendationsEnabled: Boolean = true,
    val hasJevKey: Boolean = false,
    val provider: AiProvider = AiProvider.GEMINI,
    val modelId: String = AiSubtitleModels.defaultModelFor(AiProvider.GEMINI),
    val customBaseUrl: String = "",
    val targetLanguage: String = AiSubtitleModels.AUTO_LANGUAGE,
    val mode: AiTranslationMode = AiTranslationMode.FULL,
    /** Providers that currently have a saved key (the keys themselves are never exposed here). */
    val providersWithKey: Set<AiProvider> = emptySet(),
    /** Pinned favorite model IDs for the active provider (kept permanently across live refreshes). */
    val favoriteModels: List<String> = emptyList(),
    /** Cached newest models fetched live from the active provider's API. */
    val liveModels: List<AiModelPreset> = emptyList(),
    /** User-edited per-model prices (keyed by "provider:modelid" -> in/out USD per 1M). */
    val customPrices: Map<String, Pair<Double, Double>> = emptyMap(),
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
    private const val KEY_CLOUD_UPLOAD = "cloud_upload_enabled"
    private const val KEY_JEV_ENABLED = "jev_recommendations_enabled"
    private const val KEY_JEV_API_KEY = "api_key_enc_typesafe_jev"
    private const val KEY_PROVIDER = "provider"
    private const val KEY_MODEL_PREFIX = "model_"
    private const val KEY_CUSTOM_BASE_URL = "custom_base_url"
    private const val KEY_TARGET_LANGUAGE = "target_language"
    private const val KEY_MODE = "mode"
    private const val KEY_API_KEY_PREFIX = "api_key_enc_"
    private const val KEY_FAVORITES_PREFIX = "favorites_"
    private const val KEY_LIVE_MODELS_PREFIX = "live_models_"
    private const val KEY_CUSTOM_PRICES = "custom_prices"

    private val lock = Any()
    @Volatile private var initialized = false
    private val _settings = MutableStateFlow(AiSubtitleSettings())
    val settings: StateFlow<AiSubtitleSettings> = _settings.asStateFlow()

    init {
        AiSubtitleModels.customPriceResolver = { provider, modelId ->
            _settings.value.customPrices[priceKey(provider, modelId)]
        }
    }

    fun priceKey(provider: AiProvider, modelId: String): String =
        "${provider.id}:${modelId.trim().lowercase()}"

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
        val favs = p.getString(KEY_FAVORITES_PREFIX + provider.id, "")
            .orEmpty()
            .split('\n')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinctBy { it.lowercase() }
        val live = p.getString(KEY_LIVE_MODELS_PREFIX + provider.id, "")
            .orEmpty()
            .split('\n')
            .mapNotNull { line ->
                val parts = line.split('\t')
                if (parts.size < 4 || parts[0].isBlank()) null
                else AiModelPreset(
                    provider = provider,
                    id = parts[0],
                    label = parts[1].ifBlank { parts[0] },
                    inputPerMillion = parts[2].toDoubleOrNull() ?: 0.50,
                    outputPerMillion = parts[3].toDoubleOrNull() ?: 2.0,
                )
            }
            .take(40)
        val prices = buildMap<String, Pair<Double, Double>> {
            p.getString(KEY_CUSTOM_PRICES, "").orEmpty().split('\n').forEach { line ->
                val parts = line.split('\t')
                if (parts.size >= 3 && parts[0].isNotBlank()) {
                    val inP = parts[1].toDoubleOrNull()
                    val outP = parts[2].toDoubleOrNull()
                    if (inP != null && outP != null && inP >= 0.0 && outP >= 0.0) {
                        put(parts[0].trim().lowercase(), inP to outP)
                    }
                }
            }
        }
        return AiSubtitleSettings(
            enabled = p.getBoolean(KEY_ENABLED, false),
            cloudUploadEnabled = p.getBoolean(KEY_CLOUD_UPLOAD, true),
            jevRecommendationsEnabled = p.getBoolean(KEY_JEV_ENABLED, true),
            hasJevKey = p.contains(KEY_JEV_API_KEY),
            provider = provider,
            modelId = p.getString(KEY_MODEL_PREFIX + provider.id, null)
                ?: AiSubtitleModels.defaultModelFor(provider),
            customBaseUrl = p.getString(KEY_CUSTOM_BASE_URL, "").orEmpty(),
            targetLanguage = p.getString(KEY_TARGET_LANGUAGE, AiSubtitleModels.AUTO_LANGUAGE)
                ?: AiSubtitleModels.AUTO_LANGUAGE,
            mode = AiTranslationMode.fromId(p.getString(KEY_MODE, null)),
            providersWithKey = withKey,
            favoriteModels = favs,
            liveModels = live,
            customPrices = prices,
        )
    }

    private fun reload(context: Context) {
        _settings.value = read(context)
    }

    fun setEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_ENABLED, enabled).apply()
        reload(context)
    }

    fun setCloudUploadEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_CLOUD_UPLOAD, enabled).apply()
        reload(context)
    }

    fun setJevRecommendationsEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_JEV_ENABLED, enabled).apply()
        reload(context)
    }

    fun setJevApiKey(context: Context, apiKey: String?) {
        val editor = prefs(context).edit()
        val trimmed = apiKey?.trim().orEmpty()
        if (trimmed.isEmpty()) {
            editor.remove(KEY_JEV_API_KEY)
        } else {
            val encrypted = AiKeystoreCrypto.encrypt(trimmed)
            if (encrypted == null) {
                Log.w(TAG, "Unable to encrypt Jev API key; not saving")
                return
            }
            editor.putString(KEY_JEV_API_KEY, encrypted)
        }
        editor.apply()
        reload(context)
    }

    fun getJevApiKey(context: Context): String? {
        val stored = prefs(context).getString(KEY_JEV_API_KEY, null) ?: return null
        return AiKeystoreCrypto.decrypt(stored)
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

    fun toggleFavoriteModel(context: Context, modelId: String): Boolean {
        val trimmed = modelId.trim()
        if (trimmed.isEmpty()) return false
        val provider = current(context).provider
        val existing = current(context).favoriteModels
        val already = existing.any { it.equals(trimmed, ignoreCase = true) }
        val updated = if (already) {
            existing.filterNot { it.equals(trimmed, ignoreCase = true) }
        } else {
            (listOf(trimmed) + existing).take(12)
        }
        prefs(context).edit().putString(KEY_FAVORITES_PREFIX + provider.id, updated.joinToString("\n")).apply()
        reload(context)
        return !already
    }

    fun setLiveModels(context: Context, provider: AiProvider, models: List<AiModelPreset>) {
        val encoded = models.take(40).joinToString("\n") {
            "${it.id}\t${it.label.replace('\t', ' ')}\t${it.inputPerMillion}\t${it.outputPerMillion}"
        }
        prefs(context).edit().putString(KEY_LIVE_MODELS_PREFIX + provider.id, encoded).apply()
        reload(context)
    }

    fun getModelForProvider(context: Context, provider: AiProvider): String =
        prefs(context).getString(KEY_MODEL_PREFIX + provider.id, null)
            ?: AiSubtitleModels.defaultModelFor(provider)

    fun getFavoritesForProvider(context: Context, provider: AiProvider): List<String> =
        prefs(context).getString(KEY_FAVORITES_PREFIX + provider.id, "")
            .orEmpty()
            .split('\n')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinctBy { it.lowercase() }

    fun setCustomPrice(context: Context, provider: AiProvider, modelId: String, inPrice: Double, outPrice: Double) {
        if (inPrice < 0.0 || outPrice < 0.0) return
        val updated = current(context).customPrices.toMutableMap()
        updated[priceKey(provider, modelId)] = inPrice to outPrice
        saveCustomPrices(context, updated)
    }

    fun clearCustomPrice(context: Context, provider: AiProvider, modelId: String) {
        val updated = current(context).customPrices.toMutableMap()
        updated.remove(priceKey(provider, modelId))
        saveCustomPrices(context, updated)
    }

    private fun saveCustomPrices(context: Context, map: Map<String, Pair<Double, Double>>) {
        val encoded = map.entries.joinToString("\n") { (k, v) -> "$k\t${v.first}\t${v.second}" }
        prefs(context).edit().putString(KEY_CUSTOM_PRICES, encoded).apply()
        reload(context)
    }

    fun applyVaultSnapshot(
        context: Context,
        provider: AiProvider?,
        apiKeys: Map<AiProvider, String>,
        models: Map<AiProvider, String>,
        favorites: Map<AiProvider, List<String>>,
        customPrices: Map<String, Pair<Double, Double>>,
        customBaseUrl: String?,
        targetLanguage: String?,
        mode: AiTranslationMode?,
        cloudUploadEnabled: Boolean?,
        typesafeJevApiKey: String? = null,
        jevRecommendationsEnabled: Boolean? = null,
    ) {
        val editor = prefs(context).edit()
        editor.putBoolean(KEY_ENABLED, true)
        if (provider != null) editor.putString(KEY_PROVIDER, provider.id)
        for ((p, m) in models) editor.putString(KEY_MODEL_PREFIX + p.id, m.trim())
        for ((p, favs) in favorites) editor.putString(KEY_FAVORITES_PREFIX + p.id, favs.take(12).joinToString("\n"))
        if (customBaseUrl != null) editor.putString(KEY_CUSTOM_BASE_URL, customBaseUrl.trim().trimEnd('/'))
        if (targetLanguage != null) editor.putString(KEY_TARGET_LANGUAGE, targetLanguage)
        if (mode != null) editor.putString(KEY_MODE, mode.id)
        if (cloudUploadEnabled != null) editor.putBoolean(KEY_CLOUD_UPLOAD, cloudUploadEnabled)
        if (jevRecommendationsEnabled != null) editor.putBoolean(KEY_JEV_ENABLED, jevRecommendationsEnabled)
        if (customPrices.isNotEmpty()) {
            val merged = current(context).customPrices.toMutableMap().apply { putAll(customPrices) }
            editor.putString(KEY_CUSTOM_PRICES, merged.entries.joinToString("\n") { (k, v) -> "$k\t${v.first}\t${v.second}" })
        }
        editor.apply()
        for ((p, key) in apiKeys) {
            setApiKey(context, p, key)
        }
        if (!typesafeJevApiKey.isNullOrBlank()) {
            setJevApiKey(context, typesafeJevApiKey)
        }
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
