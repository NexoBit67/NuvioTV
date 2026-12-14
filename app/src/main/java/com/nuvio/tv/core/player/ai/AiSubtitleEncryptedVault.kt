package com.nuvio.tv.core.player.ai

import android.content.Context
import android.util.Base64
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

internal object AiSubtitleEncryptedVault {
    private const val VAULT_VERSION = 1
    private const val VAULT_ALG = "PBKDF2-HMAC-SHA256+AES-256-GCM"
    private const val DEFAULT_ITERATIONS = 100_000
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    suspend fun uploadVault(context: Context, passphrase: String): Result<Int> = withContext(Dispatchers.IO) {
        runCatching {
            require(passphrase.length >= 4) { "Vault PIN must be at least 4 characters" }
            val ep = EntryPointAccessors.fromApplication(
                context.applicationContext,
                AiSubtitleCloudEntryPoint::class.java
            )
            require(!ep.auth().currentAccessTokenOrNull().isNullOrBlank()) {
                "Sign in to your Nuvio account first"
            }
            val (plaintext, keyCount) = buildPlaintextPayload(context)
            val envelope = encryptEnvelope(plaintext, passphrase)
            ep.postgrest().rpc(
                "upsert_ai_encrypted_vault",
                buildJsonObject { put("p_vault_json", envelope) }
            )
            keyCount
        }
    }

    suspend fun restoreVault(context: Context, passphrase: String): Result<Int> = withContext(Dispatchers.IO) {
        runCatching {
            require(passphrase.isNotEmpty()) { "Vault PIN is required" }
            val ep = EntryPointAccessors.fromApplication(
                context.applicationContext,
                AiSubtitleCloudEntryPoint::class.java
            )
            require(!ep.auth().currentAccessTokenOrNull().isNullOrBlank()) {
                "Sign in to your Nuvio account first"
            }
            val raw = ep.postgrest().rpc("get_ai_encrypted_vault").data.trim()
            if (raw.isEmpty() || raw == "null") {
                error("No encrypted vault found on your account yet")
            }
            val envelope = json.parseToJsonElement(raw).jsonObject
            val plaintext = decryptEnvelope(envelope, passphrase)
            applyPlaintextPayload(context, plaintext)
        }
    }

    private fun buildPlaintextPayload(context: Context): Pair<String, Int> {
        val current = AiSubtitlePreferences.current(context)
        var keyCount = 0
        val payload = buildJsonObject {
            put("v", VAULT_VERSION)
            put("provider", current.provider.id)
            put("apiKeys", buildJsonObject {
                for (p in AiProvider.entries) {
                    val k = AiSubtitlePreferences.getApiKey(context, p).orEmpty()
                    if (k.isNotBlank()) keyCount++
                    put(p.id, k)
                }
            })
            put("models", buildJsonObject {
                for (p in AiProvider.entries) {
                    put(p.id, AiSubtitlePreferences.getModelForProvider(context, p))
                }
            })
            put("favoriteModels", buildJsonObject {
                for (p in AiProvider.entries) {
                    put(p.id, JsonArray(AiSubtitlePreferences.getFavoritesForProvider(context, p).map(::JsonPrimitive)))
                }
            })
            put("customPrices", buildJsonObject {
                for ((k, pair) in current.customPrices) {
                    put(k, buildJsonObject {
                        put("in", pair.first)
                        put("out", pair.second)
                    })
                }
            })
            put("customBaseUrl", current.customBaseUrl)
            put("targetLanguage", current.targetLanguage)
            put("mode", current.mode.id)
            put("cloudUploadEnabled", current.cloudUploadEnabled)
            val jevKey = AiSubtitlePreferences.getJevApiKey(context).orEmpty()
            if (jevKey.isNotBlank()) keyCount++
            put("typesafeJevApiKey", jevKey)
            put("jevRecommendationsEnabled", current.jevRecommendationsEnabled)
        }
        return payload.toString() to keyCount
    }

    private fun applyPlaintextPayload(context: Context, plaintext: String): Int {
        val root = json.parseToJsonElement(plaintext).jsonObject
        val apiKeys = mutableMapOf<AiProvider, String>()
        (root["apiKeys"] as? JsonObject)?.forEach { (k, v) ->
            val keyVal = (v as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
            if (keyVal.isNotEmpty()) {
                val provider = AiProvider.entries.firstOrNull { it.id.equals(k, ignoreCase = true) }
                if (provider != null) apiKeys[provider] = keyVal
            }
        }
        val models = mutableMapOf<AiProvider, String>()
        (root["models"] as? JsonObject)?.forEach { (k, v) ->
            val modelVal = (v as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
            if (modelVal.isNotEmpty()) {
                val provider = AiProvider.entries.firstOrNull { it.id.equals(k, ignoreCase = true) }
                if (provider != null) models[provider] = modelVal
            }
        }
        val favorites = mutableMapOf<AiProvider, List<String>>()
        (root["favoriteModels"] as? JsonObject)?.forEach { (k, v) ->
            val arr = (v as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf(String::isNotEmpty) }
            if (arr != null) {
                val provider = AiProvider.entries.firstOrNull { it.id.equals(k, ignoreCase = true) }
                if (provider != null) favorites[provider] = arr
            }
        }
        val customPrices = mutableMapOf<String, Pair<Double, Double>>()
        (root["customPrices"] as? JsonObject)?.forEach { (k, v) ->
            val obj = v as? JsonObject ?: return@forEach
            val inP = obj["in"]?.jsonPrimitive?.doubleOrNull
            val outP = obj["out"]?.jsonPrimitive?.doubleOrNull
            if (inP != null && outP != null && inP >= 0.0 && outP >= 0.0) {
                customPrices[k.trim().lowercase()] = inP to outP
            }
        }
        AiSubtitlePreferences.applyVaultSnapshot(
            context = context,
            provider = root["provider"]?.jsonPrimitive?.contentOrNull?.let(AiProvider::fromId),
            apiKeys = apiKeys,
            models = models,
            favorites = favorites,
            customPrices = customPrices,
            customBaseUrl = root["customBaseUrl"]?.jsonPrimitive?.contentOrNull,
            targetLanguage = root["targetLanguage"]?.jsonPrimitive?.contentOrNull,
            mode = root["mode"]?.jsonPrimitive?.contentOrNull?.let(AiTranslationMode::fromId),
            cloudUploadEnabled = root["cloudUploadEnabled"]?.jsonPrimitive?.booleanOrNull,
            typesafeJevApiKey = root["typesafeJevApiKey"]?.jsonPrimitive?.contentOrNull?.trim(),
            jevRecommendationsEnabled = root["jevRecommendationsEnabled"]?.jsonPrimitive?.booleanOrNull,
        )
        val hasJev = !root["typesafeJevApiKey"]?.jsonPrimitive?.contentOrNull?.trim().isNullOrEmpty()
        return apiKeys.size + if (hasJev) 1 else 0
    }

    internal fun encryptEnvelope(plaintext: String, passphrase: String): JsonObject {
        val rng = SecureRandom()
        val salt = ByteArray(16).also(rng::nextBytes)
        val iv = ByteArray(12).also(rng::nextBytes)
        val keyBytes = deriveKey(passphrase, salt, DEFAULT_ITERATIONS)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(128, iv))
        val ct = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
        return buildJsonObject {
            put("v", VAULT_VERSION)
            put("alg", VAULT_ALG)
            put("iter", DEFAULT_ITERATIONS)
            put("salt", Base64.encodeToString(salt, Base64.NO_WRAP))
            put("iv", Base64.encodeToString(iv, Base64.NO_WRAP))
            put("ct", Base64.encodeToString(ct, Base64.NO_WRAP))
        }
    }

    internal fun decryptEnvelope(envelope: JsonObject, passphrase: String): String {
        val version = envelope["v"]?.jsonPrimitive?.intOrNull ?: error("Unsupported vault format")
        require(version == VAULT_VERSION) { "Unsupported vault version: $version" }
        val iter = (envelope["iter"]?.jsonPrimitive?.intOrNull ?: DEFAULT_ITERATIONS).coerceIn(10_000, 600_000)
        val salt = Base64.decode(envelope["salt"]?.jsonPrimitive?.contentOrNull ?: error("Missing salt"), Base64.DEFAULT)
        val iv = Base64.decode(envelope["iv"]?.jsonPrimitive?.contentOrNull ?: error("Missing iv"), Base64.DEFAULT)
        val ct = Base64.decode(envelope["ct"]?.jsonPrimitive?.contentOrNull ?: error("Missing ct"), Base64.DEFAULT)
        val keyBytes = deriveKey(passphrase, salt, iter)
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(128, iv))
            String(cipher.doFinal(ct), Charsets.UTF_8)
        } catch (_: Exception) {
            error("Wrong vault PIN or corrupted vault")
        }
    }

    private fun deriveKey(passphrase: String, salt: ByteArray, iterations: Int): ByteArray {
        val spec = PBEKeySpec(passphrase.toCharArray(), salt, iterations, 256)
        return try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }
}
