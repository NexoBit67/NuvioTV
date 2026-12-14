package com.nuvio.tv.core.player.ai

import android.content.Context
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.CancellationException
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
import okio.ByteString.Companion.decodeBase64
import okio.ByteString.Companion.toByteString
import java.security.NoSuchAlgorithmException
import java.security.SecureRandom
import java.util.Locale
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

internal object AiSubtitleEncryptedVault {
    private const val VAULT_VERSION = 1
    private const val VAULT_ALG = "PBKDF2-HMAC-SHA256+AES-256-GCM"
    private const val DEFAULT_ITERATIONS = 100_000
    private const val MIN_ITERATIONS = 10_000
    private const val MAX_ITERATIONS = 600_000
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    suspend fun uploadVault(context: Context, passphrase: String): Result<Int> = withContext(Dispatchers.IO) {
        try {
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
            Result.success(keyCount)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Result.failure(e)
        }
    }

    suspend fun restoreVault(context: Context, passphrase: String): Result<Int> = withContext(Dispatchers.IO) {
        try {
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
            Result.success(applyPlaintextPayload(context, plaintext))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Result.failure(e)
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
                customPrices[k.trim().lowercase(Locale.ROOT)] = inP to outP
            }
        }
        val jevKey = root["typesafeJevApiKey"]?.jsonPrimitive?.contentOrNull?.trim()
        val expectedKeys = apiKeys.size + if (!jevKey.isNullOrEmpty()) 1 else 0
        val savedKeys = AiSubtitlePreferences.applyVaultSnapshot(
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
            typesafeJevApiKey = jevKey,
            jevRecommendationsEnabled = root["jevRecommendationsEnabled"]?.jsonPrimitive?.booleanOrNull,
        )
        if (savedKeys < expectedKeys) {
            error("Restored vault decrypted, but failed to encrypt ${expectedKeys - savedKeys} API key(s) in device keystore")
        }
        return savedKeys
    }

    internal fun encryptEnvelope(plaintext: String, passphrase: String, iterations: Int = DEFAULT_ITERATIONS): JsonObject {
        val rng = SecureRandom()
        val salt = ByteArray(16).also(rng::nextBytes)
        val iv = ByteArray(12).also(rng::nextBytes)
        val keyBytes = deriveKey(passphrase, salt, iterations)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(128, iv))
        val ct = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
        return buildJsonObject {
            put("v", VAULT_VERSION)
            put("alg", VAULT_ALG)
            put("iter", iterations)
            put("salt", salt.toByteString().base64())
            put("iv", iv.toByteString().base64())
            put("ct", ct.toByteString().base64())
        }
    }

    internal fun decryptEnvelope(envelope: JsonObject, passphrase: String): String {
        val version = envelope["v"]?.jsonPrimitive?.intOrNull ?: error("Unsupported vault format")
        require(version == VAULT_VERSION) { "Unsupported vault version: $version" }
        envelope["alg"]?.jsonPrimitive?.contentOrNull?.let { alg ->
            require(alg == VAULT_ALG) { "Unsupported vault algorithm: $alg" }
        }
        val iter = envelope["iter"]?.jsonPrimitive?.intOrNull ?: DEFAULT_ITERATIONS
        require(iter in MIN_ITERATIONS..MAX_ITERATIONS) { "Unsupported vault iteration count: $iter" }
        val salt = envelope["salt"]?.jsonPrimitive?.contentOrNull?.decodeBase64()?.toByteArray()
            ?: error("Missing or invalid salt")
        require(salt.isNotEmpty()) { "Invalid vault salt" }
        val iv = envelope["iv"]?.jsonPrimitive?.contentOrNull?.decodeBase64()?.toByteArray()
            ?: error("Missing or invalid iv")
        require(iv.size == 12) { "Invalid vault IV length" }
        val ct = envelope["ct"]?.jsonPrimitive?.contentOrNull?.decodeBase64()?.toByteArray()
            ?: error("Missing or invalid ct")
        require(ct.size >= 16) { "Invalid vault ciphertext length" }
        val keyBytes = deriveKey(passphrase, salt, iter)
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(128, iv))
            String(cipher.doFinal(ct), Charsets.UTF_8)
        } catch (_: Exception) {
            error("Wrong vault PIN or corrupted vault")
        }
    }

    internal fun deriveKey(passphrase: String, salt: ByteArray, iterations: Int): ByteArray {
        val spec = PBEKeySpec(passphrase.toCharArray(), salt, iterations, 256)
        return try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        } catch (_: NoSuchAlgorithmException) {
            val pwBytes = passphrase.toByteArray(Charsets.UTF_8)
            try {
                pbkdf2HmacSha256(pwBytes, salt, iterations, 32)
            } finally {
                pwBytes.fill(0)
            }
        } finally {
            spec.clearPassword()
        }
    }

    /** RFC 2898 PBKDF2-HMAC-SHA256 fallback for Android API 24-25 (where PBKDF2WithHmacSHA256 is unavailable). */
    internal fun pbkdf2HmacSha256(
        password: ByteArray,
        salt: ByteArray,
        iterations: Int,
        keyLengthBytes: Int = 32,
    ): ByteArray {
        require(iterations > 0) { "Iterations must be positive" }
        require(keyLengthBytes > 0) { "Key length must be positive" }
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(password, "HmacSHA256"))
        val hashLen = mac.macLength
        val blocks = (keyLengthBytes + hashLen - 1) / hashLen
        val output = ByteArray(blocks * hashLen)
        val blockIndex = ByteArray(4)
        for (block in 1..blocks) {
            blockIndex[0] = (block ushr 24).toByte()
            blockIndex[1] = (block ushr 16).toByte()
            blockIndex[2] = (block ushr 8).toByte()
            blockIndex[3] = block.toByte()
            mac.reset()
            mac.update(salt)
            mac.update(blockIndex)
            var u = mac.doFinal()
            val t = u.copyOf()
            for (i in 1 until iterations) {
                u = mac.doFinal(u)
                for (j in t.indices) {
                    t[j] = (t[j].toInt() xor u[j].toInt()).toByte()
                }
            }
            System.arraycopy(t, 0, output, (block - 1) * hashLen, hashLen)
        }
        return if (output.size == keyLengthBytes) output else output.copyOf(keyLengthBytes)
    }
}
