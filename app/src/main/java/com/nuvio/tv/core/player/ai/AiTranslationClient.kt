package com.nuvio.tv.core.player.ai

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resumeWithException

class AiTranslationException(message: String, val httpCode: Int? = null, cause: Throwable? = null) :
    IOException(message, cause)

data class AiClientConfig(
    val provider: AiProvider,
    val apiKey: String,
    val modelId: String,
    val baseUrl: String,
)

data class AiTranslationRequest(
    val lines: List<String>,
    val contextLines: List<String>,
    val targetLanguage: AiTargetLanguage,
    val sourceLanguageHint: String?,
    val titleHint: String?,
    val followingContext: List<String> = emptyList(),
)

/** Minimal multi-provider chat client used for subtitle translation. */
class AiTranslationClient(
    private val httpClient: OkHttpClient = defaultHttpClient,
) {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    suspend fun translate(config: AiClientConfig, request: AiTranslationRequest): List<String> {
        if (request.lines.isEmpty()) return emptyList()
        val system = buildSystemPrompt(request)
        val user = buildUserPrompt(request)
        var lastError: Exception? = null
        repeat(MAX_ATTEMPTS) { attempt ->
            try {
                val raw = complete(config, system, user, expectJson = true)
                val parsed = parseTranslationArray(raw)
                if (parsed.size == request.lines.size && parsed.none { it.isBlank() }) return parsed
                // Never pad or truncate. A single missing line would shift the remaining dialogue.
                lastError = AiTranslationException("Expected " + request.lines.size + " non-empty translations, got " + parsed.count { it.isNotBlank() })
            } catch (e: AiTranslationException) {
                lastError = e
                val retryable = e.httpCode == null || e.httpCode in RETRYABLE_CODES
                if (!retryable) throw e
            }
            if (attempt < MAX_ATTEMPTS - 1) {
                delay(RETRY_DELAY_MS * (attempt + 1))
            }
        }
        throw lastError ?: AiTranslationException("Translation failed")
    }

    suspend fun testConnection(config: AiClientConfig): Result<String> = try {
        val reply = complete(config, "Reply with the single word OK.", "Say OK", expectJson = false)
        Result.success(reply.trim().take(40))
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        Result.failure(e)
    }

    suspend fun fetchLatestModels(config: AiClientConfig, limit: Int = 4): Result<List<AiModelPreset>> =
        withContext(Dispatchers.IO) {
            try {
                val base = config.baseUrl.trimEnd('/')
                val modelsUrl = if (config.provider == AiProvider.GEMINI) {
                    "$base/models?pageSize=1000"
                } else {
                    "$base/models"
                }
                val builder = Request.Builder().url(modelsUrl).get()
                when (config.provider) {
                    AiProvider.GEMINI -> builder.header("x-goog-api-key", config.apiKey)
                    AiProvider.ANTHROPIC -> builder
                        .header("x-api-key", config.apiKey)
                        .header("anthropic-version", "2023-06-01")
                    else -> builder.header("Authorization", "Bearer ${config.apiKey}")
                }
                val (code, text) = executeHttp(builder.build())
                if (code !in 200..299) {
                    throw AiTranslationException("HTTP $code: ${extractErrorMessage(text)}", code)
                }
                val models = AiSubtitleModels.selectTopLatestModels(config.provider, text, limit)
                if (models.isEmpty()) throw AiTranslationException("No compatible text models returned")
                Result.success(models)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                Result.failure(e)
            }
        }

    private suspend fun executeHttp(request: Request): Pair<Int, String> =
        suspendCancellableCoroutine { cont ->
            val call = httpClient.newCall(request)
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) cont.resumeWithException(e)
                }

                override fun onResponse(call: Call, response: Response) {
                    try {
                        response.use { resp ->
                            val text = resp.body?.string().orEmpty()
                            if (cont.isActive) cont.resumeWith(Result.success(resp.code to text))
                        }
                    } catch (e: IOException) {
                        if (cont.isActive) cont.resumeWithException(e)
                    }
                }
            })
        }

    private suspend fun complete(
        config: AiClientConfig,
        system: String,
        user: String,
        expectJson: Boolean = true,
    ): String =
        withContext(Dispatchers.IO) {
            val useTemperature = supportsCustomTemperature(config.modelId)
            try {
                executeComplete(config, system, user, includeTemperature = useTemperature, expectJson = expectJson)
            } catch (e: AiTranslationException) {
                if (useTemperature && isUnsupportedTemperatureError(e)) {
                    executeComplete(config, system, user, includeTemperature = false, expectJson = expectJson)
                } else {
                    throw e
                }
            }
        }

    private suspend fun executeComplete(
        config: AiClientConfig,
        system: String,
        user: String,
        includeTemperature: Boolean,
        expectJson: Boolean,
    ): String {
        val request = when (config.provider) {
            AiProvider.GEMINI -> geminiRequest(config, system, user, includeTemperature, expectJson)
            AiProvider.ANTHROPIC -> anthropicRequest(config, system, user, includeTemperature)
            AiProvider.OPENAI, AiProvider.OPENROUTER, AiProvider.CUSTOM -> openAiRequest(config, system, user, includeTemperature)
        }
        val body = try {
            val (code, text) = executeHttp(request)
            if (code !in 200..299) {
                throw AiTranslationException(
                    "HTTP $code: ${extractErrorMessage(text)}",
                    httpCode = code
                )
            }
            text
        } catch (e: CancellationException) {
            throw e
        } catch (e: AiTranslationException) {
            throw e
        } catch (e: IOException) {
            throw AiTranslationException("Network error: ${e.message}", cause = e)
        }
        return extractReplyText(config.provider, body)
    }

    private fun geminiRequest(
        config: AiClientConfig,
        system: String,
        user: String,
        includeTemperature: Boolean,
        expectJson: Boolean,
    ): Request {
        val payload = buildJsonObject {
            putJsonObject("systemInstruction") {
                putJsonArray("parts") { add(buildJsonObject { put("text", system) }) }
            }
            putJsonArray("contents") {
                add(buildJsonObject {
                    put("role", "user")
                    putJsonArray("parts") { add(buildJsonObject { put("text", user) }) }
                })
            }
            if (includeTemperature || expectJson) {
                putJsonObject("generationConfig") {
                    if (includeTemperature) put("temperature", 0.2)
                    if (expectJson) put("responseMimeType", "application/json")
                }
            }
        }
        val base = config.baseUrl.trimEnd('/')
        val cleanModelId = config.modelId.trim().removePrefix("models/")
        return Request.Builder()
            .url("$base/models/$cleanModelId:generateContent")
            .header("x-goog-api-key", config.apiKey)
            .post(payload.toString().toRequestBody(JSON_MEDIA))
            .build()
    }

    private fun anthropicRequest(
        config: AiClientConfig,
        system: String,
        user: String,
        includeTemperature: Boolean
    ): Request {
        val payload = buildJsonObject {
            put("model", config.modelId)
            put("max_tokens", 8192)
            if (includeTemperature) put("temperature", 0.2)
            put("system", system)
            putJsonArray("messages") {
                add(buildJsonObject {
                    put("role", "user")
                    put("content", user)
                })
            }
        }
        return Request.Builder()
            .url("${config.baseUrl.trimEnd('/')}/messages")
            .header("x-api-key", config.apiKey)
            .header("anthropic-version", "2023-06-01")
            .post(payload.toString().toRequestBody(JSON_MEDIA))
            .build()
    }

    private fun openAiRequest(
        config: AiClientConfig,
        system: String,
        user: String,
        includeTemperature: Boolean
    ): Request {
        val payload = buildJsonObject {
            put("model", config.modelId)
            if (includeTemperature) put("temperature", 0.2)
            putJsonArray("messages") {
                add(buildJsonObject { put("role", "system"); put("content", system) })
                add(buildJsonObject { put("role", "user"); put("content", user) })
            }
        }
        val builder = Request.Builder()
            .url("${config.baseUrl.trimEnd('/')}/chat/completions")
            .header("Authorization", "Bearer ${config.apiKey}")
            .post(payload.toString().toRequestBody(JSON_MEDIA))
        if (config.provider == AiProvider.OPENROUTER) {
            builder.header("HTTP-Referer", "https://nuvio.tv").header("X-Title", "Nuvio TV")
        }
        return builder.build()
    }

    private fun extractReplyText(provider: AiProvider, body: String): String {
        val root = try {
            json.parseToJsonElement(body).jsonObject
        } catch (e: Exception) {
            throw AiTranslationException("Invalid response from provider", cause = e)
        }
        val text = try {
            when (provider) {
                AiProvider.GEMINI -> root["candidates"]!!.jsonArray[0].jsonObject["content"]!!
                    .jsonObject["parts"]!!.jsonArray
                    .filter { it.jsonObject["thought"]?.jsonPrimitive?.booleanOrNull != true }
                    .joinToString("") { it.jsonObject["text"]?.jsonPrimitive?.contentOrNull.orEmpty() }
                AiProvider.ANTHROPIC -> root["content"]!!.jsonArray
                    .filter { it.jsonObject["type"]?.jsonPrimitive?.contentOrNull == "text" }
                    .joinToString("") { it.jsonObject["text"]?.jsonPrimitive?.contentOrNull.orEmpty() }
                else -> root["choices"]!!.jsonArray[0].jsonObject["message"]!!
                    .jsonObject["content"]?.jsonPrimitive?.contentOrNull.orEmpty()
            }
        } catch (e: Exception) {
            throw AiTranslationException("Unexpected response format", cause = e)
        }
        if (text.isBlank()) throw AiTranslationException("Empty reply from model")
        return text
    }

    private fun extractErrorMessage(body: String): String = runCatching {
        val root = json.parseToJsonElement(body)
        val error = (root as? JsonObject)?.get("error")
        when (error) {
            is JsonObject -> error["message"]?.jsonPrimitive?.contentOrNull
            is JsonPrimitive -> error.contentOrNull
            else -> null
        } ?: body.take(200)
    }.getOrDefault(body.take(200))

    companion object {
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
        private const val MAX_ATTEMPTS = 3
        private const val RETRY_DELAY_MS = 1_200L
        private val RETRYABLE_CODES = setOf(408, 429, 500, 502, 503, 504, 529)
        private val FIXED_TEMPERATURE_PREFIXES = listOf("gpt-5", "gpt-6", "o1", "o3", "o4")

        internal fun supportsCustomTemperature(modelId: String): Boolean {
            val normalized = modelId.trim().lowercase(Locale.ROOT)
            if (normalized.isEmpty()) return true
            val bare = normalized.substringAfterLast('/')
            return FIXED_TEMPERATURE_PREFIXES.none { prefix ->
                bare == prefix ||
                    (bare.startsWith(prefix) && bare[prefix.length] in charArrayOf('.', '-', '_'))
            }
        }

        internal fun isUnsupportedTemperatureError(error: AiTranslationException): Boolean =
            error.httpCode == 400 && error.message?.contains("temperature", ignoreCase = true) == true

        val defaultHttpClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(20, TimeUnit.SECONDS)
                .readTimeout(120, TimeUnit.SECONDS)
                .writeTimeout(30, TimeUnit.SECONDS)
                .build()
        }

        internal fun buildSystemPrompt(request: AiTranslationRequest): String = buildString {
            append("You are a professional subtitle translator. Translate each subtitle line into ")
            append(request.targetLanguage.englishName)
            append(". Keep the meaning, tone, slang and names natural for viewers; keep lines short and readable. ")
            append("Preserve line breaks (\\n) inside a line. Do not merge, split, reorder or skip lines. ")
            append("Use the surrounding dialogue for consistent names, gender and tone. Do not translate context lines. ")
            append("Reply ONLY with a JSON array of strings, exactly one translated string per input line, in order.")
        }

        internal fun buildUserPrompt(request: AiTranslationRequest): String {
            val payload = buildJsonObject {
                request.titleHint?.takeIf { it.isNotBlank() }?.let { put("title", it) }
                request.sourceLanguageHint?.takeIf { it.isNotBlank() }?.let { put("source_language", it) }
                put("target_language", request.targetLanguage.englishName)
                if (request.contextLines.isNotEmpty()) {
                    put("previous_context_do_not_translate", JsonArray(request.contextLines.map(::JsonPrimitive)))
                }
                if (request.followingContext.isNotEmpty()) {
                    put("following_context_do_not_translate", JsonArray(request.followingContext.map(::JsonPrimitive)))
                }
                put("count", request.lines.size)
                put("lines", JsonArray(request.lines.map(::JsonPrimitive)))
            }
            return payload.toString()
        }

        /** Accepts a raw JSON array, a fenced ```json block, or an object wrapping the array. */
        internal fun parseTranslationArray(raw: String): List<String> {
            val json = Json { isLenient = true }
            var text = raw.trim()
            val fence = Regex("```(?:json)?\\s*([\\s\\S]*?)```").find(text)
            if (fence != null) text = fence.groupValues[1].trim()
            val start = text.indexOfFirst { it == '[' || it == '{' }
            if (start > 0) text = text.substring(start)
            val element: JsonElement = try {
                json.parseToJsonElement(text)
            } catch (_: Exception) {
                val end = text.lastIndexOf(']')
                val open = text.indexOf('[')
                if (open < 0 || end <= open) throw AiTranslationException("Model reply is not JSON")
                try {
                    json.parseToJsonElement(text.substring(open, end + 1))
                } catch (e: Exception) {
                    throw AiTranslationException("Model reply is not JSON", cause = e)
                }
            }
            val array = when (element) {
                is JsonArray -> element
                is JsonObject -> element.values.firstOrNull { it is JsonArray } as? JsonArray
                    ?: throw AiTranslationException("Model reply has no array")
                else -> throw AiTranslationException("Model reply has no array")
            }
            return array.map { item ->
                when (item) {
                    is JsonPrimitive -> item.contentOrNull.orEmpty()
                    is JsonObject -> (item["text"] ?: item["translation"])
                        ?.let { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()
                    else -> ""
                }
            }
        }
    }
}
