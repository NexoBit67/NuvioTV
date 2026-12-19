package com.nuvio.tv.core.player.ai

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.util.Locale
import kotlin.math.ceil

/** AI subtitle translation: providers, model presets, pricing and cost estimation. */
enum class AiProvider(val id: String, val displayName: String, val defaultBaseUrl: String) {
    GEMINI("gemini", "Google Gemini", "https://generativelanguage.googleapis.com/v1beta"),
    OPENAI("openai", "OpenAI", "https://api.openai.com/v1"),
    ANTHROPIC("anthropic", "Anthropic (Claude)", "https://api.anthropic.com/v1"),
    OPENROUTER("openrouter", "OpenRouter", "https://openrouter.ai/api/v1"),
    CUSTOM("custom", "Custom (OpenAI-compatible)", "");

    companion object {
        fun fromId(id: String?): AiProvider = entries.firstOrNull { it.id == id } ?: GEMINI
    }
}

data class AiModelPreset(
    val provider: AiProvider,
    val id: String,
    val label: String,
    /** USD per 1M input tokens. */
    val inputPerMillion: Double,
    /** USD per 1M output tokens. */
    val outputPerMillion: Double,
)

enum class AiTranslationMode(val id: String) {
    /** Translate the whole subtitle in the background, starting at the playhead. */
    FULL("full"),
    /** Translate rolling windows just ahead of playback (cheaper if you stop watching). */
    WINDOWED("windowed");

    companion object {
        fun fromId(id: String?): AiTranslationMode = entries.firstOrNull { it.id == id } ?: FULL
    }
}

data class AiTargetLanguage(val code: String, val englishName: String, val nativeName: String)

object AiSubtitleModels {
    val presets: List<AiModelPreset> = listOf(
        // Google Gemini (4 newest + popular fallbacks)
        AiModelPreset(AiProvider.GEMINI, "gemini-3.5-flash-lite", "Gemini 3.5 Flash-Lite", 0.30, 2.50),
        AiModelPreset(AiProvider.GEMINI, "gemini-4-hydrogen", "Gemini 4 Hydrogen", 1.50, 7.50),
        AiModelPreset(AiProvider.GEMINI, "gemini-4-neon", "Gemini 4 Neon", 3.00, 15.0),
        AiModelPreset(AiProvider.GEMINI, "gemini-4-carbon", "Gemini 4 Carbon", 4.00, 20.0),
        AiModelPreset(AiProvider.GEMINI, "gemini-2.5-flash-lite", "Gemini 2.5 Flash-Lite", 0.10, 0.40),
        AiModelPreset(AiProvider.GEMINI, "gemini-2.5-flash", "Gemini 2.5 Flash", 0.30, 2.50),
        AiModelPreset(AiProvider.GEMINI, "gemini-2.5-pro", "Gemini 2.5 Pro", 1.25, 10.0),
        // OpenAI (4 newest + popular fallbacks)
        AiModelPreset(AiProvider.OPENAI, "gpt-5-nano", "GPT-5 nano", 0.05, 0.40),
        AiModelPreset(AiProvider.OPENAI, "gpt-5-mini", "GPT-5 mini", 0.25, 2.00),
        AiModelPreset(AiProvider.OPENAI, "gpt-5.1", "GPT-5.1", 1.25, 10.0),
        AiModelPreset(AiProvider.OPENAI, "gpt-5.2", "GPT-5.2", 1.75, 14.0),
        AiModelPreset(AiProvider.OPENAI, "gpt-5", "GPT-5", 1.25, 10.0),
        AiModelPreset(AiProvider.OPENAI, "gpt-4.1-nano", "GPT-4.1 nano", 0.10, 0.40),
        AiModelPreset(AiProvider.OPENAI, "gpt-4.1-mini", "GPT-4.1 mini", 0.40, 1.60),
        AiModelPreset(AiProvider.OPENAI, "gpt-4o-mini", "GPT-4o mini", 0.15, 0.60),
        // Anthropic (4 newest + popular fallbacks)
        AiModelPreset(AiProvider.ANTHROPIC, "claude-haiku-5-5", "Claude Haiku 5.5", 0.10, 0.50),
        AiModelPreset(AiProvider.ANTHROPIC, "claude-sonnet-5-5", "Claude Sonnet 5.5", 2.00, 10.0),
        AiModelPreset(AiProvider.ANTHROPIC, "claude-opus-5-5", "Claude Opus 5.5", 4.00, 20.0),
        AiModelPreset(AiProvider.ANTHROPIC, "claude-fable-5-2", "Claude Fable 5.2", 8.00, 40.0),
        AiModelPreset(AiProvider.ANTHROPIC, "claude-haiku-4-5", "Claude Haiku 4.5", 1.00, 5.00),
        AiModelPreset(AiProvider.ANTHROPIC, "claude-sonnet-4-5", "Claude Sonnet 4.5", 3.00, 15.0),
        // OpenRouter (4 newest + popular fallbacks)
        AiModelPreset(AiProvider.OPENROUTER, "google/gemini-3.5-flash-lite", "Gemini 3.5 Flash-Lite", 0.30, 2.50),
        AiModelPreset(AiProvider.OPENROUTER, "openai/gpt-5-mini", "GPT-5 mini", 0.25, 2.00),
        AiModelPreset(AiProvider.OPENROUTER, "anthropic/claude-haiku-5-5", "Claude Haiku 5.5", 0.10, 0.50),
        AiModelPreset(AiProvider.OPENROUTER, "google/gemini-4-hydrogen", "Gemini 4 Hydrogen", 1.50, 7.50),
        AiModelPreset(AiProvider.OPENROUTER, "openai/gpt-5-nano", "GPT-5 nano", 0.05, 0.40),
        AiModelPreset(AiProvider.OPENROUTER, "google/gemini-2.5-flash", "Gemini 2.5 Flash", 0.30, 2.50),
        AiModelPreset(AiProvider.OPENROUTER, "deepseek/deepseek-chat-v3-0324", "DeepSeek V3", 0.27, 1.10),
        AiModelPreset(AiProvider.OPENROUTER, "anthropic/claude-sonnet-5-5", "Claude Sonnet 5.5", 2.00, 10.0),
    )

    private val nonTextRe = Regex("(embed|imagen|veo|tts|whisper|dall-e|image|audio|realtime|moderation|transcribe|sora|aqa|bison|learnlm|robotics|computer-use|decision|search-preview|davinci|babbage|curie|ada)", RegexOption.IGNORE_CASE)
    private val datedSnapshotRe = Regex("-\\d{4}-\\d{2}-\\d{2}$|-\\d{8}$|-\\d{3}$")
    private val versionRankRe = Regex("(?:gemini|gpt|claude-[a-z]+)[-_]?(\\d+)(?:[._-](\\d+))?", RegexOption.IGNORE_CASE)
    private val openAiChatRe = Regex("^(gpt-|o[1-9](?:$|[-.])|chatgpt-)", RegexOption.IGNORE_CASE)
    private val lenientJson = Json { ignoreUnknownKeys = true; isLenient = true }

    private fun versionRank(id: String): Long {
        val m = versionRankRe.find(id) ?: return 0L
        val major = m.groupValues[1].toLongOrNull() ?: 0L
        val minor = m.groupValues.getOrNull(2)?.toLongOrNull() ?: 0L
        return major * 100L + minor
    }

    /** Parses a provider `/models` JSON payload and returns the top [limit] (default 4) newest text models. */
    fun selectTopLatestModels(provider: AiProvider, rawJson: String, limit: Int = 4): List<AiModelPreset> {
        val root = runCatching { lenientJson.parseToJsonElement(rawJson).jsonObject }.getOrNull() ?: return emptyList()
        data class Ranked(val preset: AiModelPreset, val rank: Long)
        val ranked = mutableListOf<Ranked>()

        when (provider) {
            AiProvider.GEMINI -> {
                val arr = root["models"] as? JsonArray ?: return emptyList()
                for (el in arr) {
                    val obj = el as? JsonObject ?: continue
                    val methods = (obj["supportedGenerationMethods"] as? JsonArray)
                        ?.mapNotNull { it.jsonPrimitive.contentOrNull }.orEmpty()
                    if (methods.isNotEmpty() && "generateContent" !in methods) continue
                    val id = obj["name"]?.jsonPrimitive?.contentOrNull?.removePrefix("models/")?.trim().orEmpty()
                    if (id.isBlank() || !id.startsWith("gemini", ignoreCase = true)) continue
                    if (nonTextRe.containsMatchIn(id) || datedSnapshotRe.containsMatchIn(id)) continue
                    val known = findPreset(provider, id)
                    val label = obj["displayName"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                        ?: known?.label ?: id
                    val rank = versionRank(id) * 10L - if (id.contains("preview") || id.contains("exp")) 1L else 0L
                    ranked += Ranked(
                        AiModelPreset(provider, id, label, known?.inputPerMillion ?: 0.50, known?.outputPerMillion ?: 2.50),
                        rank
                    )
                }
            }
            AiProvider.ANTHROPIC -> {
                val arr = root["data"] as? JsonArray ?: return emptyList()
                for (el in arr) {
                    val obj = el as? JsonObject ?: continue
                    val id = obj["id"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                    if (id.isBlank() || nonTextRe.containsMatchIn(id)) continue
                    val known = findPreset(provider, id)
                    val label = obj["display_name"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                        ?: known?.label ?: id
                    val created = obj["created_at"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val rank = created.replace(Regex("[^0-9]"), "").take(14).toLongOrNull() ?: versionRank(id)
                    ranked += Ranked(
                        AiModelPreset(provider, id, label, known?.inputPerMillion ?: 1.0, known?.outputPerMillion ?: 5.0),
                        rank
                    )
                }
            }
            else -> {
                val arr = root["data"] as? JsonArray ?: return emptyList()
                for (el in arr) {
                    val obj = el as? JsonObject ?: continue
                    val id = obj["id"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                    if (id.isBlank() || nonTextRe.containsMatchIn(id)) continue
                    if (provider == AiProvider.OPENAI && (!openAiChatRe.containsMatchIn(id) || datedSnapshotRe.containsMatchIn(id))) continue
                    val known = findPreset(provider, id)
                    val pricing = obj["pricing"] as? JsonObject
                    val inPrice = pricing?.get("prompt")?.jsonPrimitive?.contentOrNull?.toDoubleOrNull()
                        ?.takeIf { it >= 0.0 }?.times(1_000_000.0)
                        ?: known?.inputPerMillion ?: 0.50
                    val outPrice = pricing?.get("completion")?.jsonPrimitive?.contentOrNull?.toDoubleOrNull()
                        ?.takeIf { it >= 0.0 }?.times(1_000_000.0)
                        ?: known?.outputPerMillion ?: 2.0
                    val label = obj["name"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                        ?: known?.label ?: id
                    val created = obj["created"]?.jsonPrimitive?.longOrNull ?: 0L
                    ranked += Ranked(
                        AiModelPreset(provider, id, label, inPrice, outPrice),
                        if (created > 0L) created else versionRank(id)
                    )
                }
            }
        }

        val seen = HashSet<String>()
        return ranked.sortedByDescending { it.rank }
            .map { it.preset }
            .filter { seen.add(it.id.lowercase(Locale.ROOT)) }
            .take(limit)
    }

    fun presetsFor(provider: AiProvider): List<AiModelPreset> = presets.filter { it.provider == provider }

    fun defaultModelFor(provider: AiProvider): String = presetsFor(provider).firstOrNull()?.id ?: ""

    fun findPreset(provider: AiProvider, modelId: String): AiModelPreset? =
        presets.firstOrNull { it.provider == provider && it.id.equals(modelId, ignoreCase = true) }

    /** Optional per-model price override resolver wired by [AiSubtitlePreferences]. */
    @Volatile
    var customPriceResolver: ((AiProvider, String) -> Pair<Double, Double>?)? = null

    /** Unknown/custom models are priced like a mid-tier model so the estimate errs high. */
    fun pricingFor(provider: AiProvider, modelId: String): Pair<Double, Double> {
        customPriceResolver?.invoke(provider, modelId)?.let { return it }
        val preset = findPreset(provider, modelId)
        return if (preset != null) preset.inputPerMillion to preset.outputPerMillion else 0.50 to 2.0
    }

    val targetLanguages: List<AiTargetLanguage> = listOf(
        AiTargetLanguage("he", "Hebrew", "עברית"),
        AiTargetLanguage("en", "English", "English"),
        AiTargetLanguage("ar", "Arabic", "العربية"),
        AiTargetLanguage("ru", "Russian", "Русский"),
        AiTargetLanguage("es", "Spanish", "Español"),
        AiTargetLanguage("fr", "French", "Français"),
        AiTargetLanguage("de", "German", "Deutsch"),
        AiTargetLanguage("it", "Italian", "Italiano"),
        AiTargetLanguage("pt", "Portuguese", "Português"),
        AiTargetLanguage("tr", "Turkish", "Türkçe"),
        AiTargetLanguage("pl", "Polish", "Polski"),
        AiTargetLanguage("nl", "Dutch", "Nederlands"),
        AiTargetLanguage("uk", "Ukrainian", "Українська"),
        AiTargetLanguage("ro", "Romanian", "Română"),
        AiTargetLanguage("hu", "Hungarian", "Magyar"),
        AiTargetLanguage("el", "Greek", "Ελληνικά"),
        AiTargetLanguage("fa", "Persian", "فارسی"),
        AiTargetLanguage("hi", "Hindi", "हिन्दी"),
        AiTargetLanguage("ja", "Japanese", "日本語"),
        AiTargetLanguage("ko", "Korean", "한국어"),
        AiTargetLanguage("zh", "Chinese (Simplified)", "简体中文"),
    )

    const val AUTO_LANGUAGE = "auto"

    private val legacyCodes = mapOf("iw" to "he", "heb" to "he", "eng" to "en", "ara" to "ar", "rus" to "ru")

    fun normalizeLanguageCode(code: String?): String? {
        val raw = code?.trim()?.lowercase(Locale.ROOT)?.substringBefore('-')?.substringBefore('_')
        if (raw.isNullOrBlank()) return null
        return legacyCodes[raw] ?: raw
    }

    /** Resolves "auto" against the user's preferred subtitle language, then falls back to the device locale. */
    fun resolveTargetLanguage(setting: String, preferredSubtitleLanguage: String?): AiTargetLanguage {
        val code = if (setting == AUTO_LANGUAGE) {
            normalizeLanguageCode(preferredSubtitleLanguage)?.takeIf { it != "none" && it != "off" }
                ?: normalizeLanguageCode(Locale.getDefault().language)
                ?: "en"
        } else {
            normalizeLanguageCode(setting) ?: "en"
        }
        return targetLanguages.firstOrNull { it.code == code }
            ?: AiTargetLanguage(code, Locale(code).getDisplayLanguage(Locale.ENGLISH).ifBlank { code }, code)
    }

    private val rtlLanguages = setOf("he", "ar", "fa", "ur", "yi")

    fun isRtl(code: String): Boolean = normalizeLanguageCode(code) in rtlLanguages
}

/** Rough token estimate: ~4 chars per token for Latin text, plus per-cue JSON overhead. */
object AiCostEstimator {
    const val PROMPT_OVERHEAD_TOKENS_PER_BATCH = 260
    const val TOKENS_PER_CUE_OVERHEAD = 9
    const val DEFAULT_BATCH_SIZE = AiBatchPlanner.BATCH_SIZE

    fun estimateTokens(text: String): Int = ceil(text.length / 3.6).toInt().coerceAtLeast(1)

    data class Estimate(
        val cueCount: Int,
        val inputTokens: Int,
        val outputTokens: Int,
        val costUsd: Double,
    )

    fun estimate(
        cueTexts: List<String>,
        provider: AiProvider,
        modelId: String,
        targetLanguageCode: String,
        batchSize: Int = DEFAULT_BATCH_SIZE,
    ): Estimate {
        if (cueTexts.isEmpty()) return Estimate(0, 0, 0, 0.0)
        val textTokens = cueTexts.sumOf { estimateTokens(it) + TOKENS_PER_CUE_OVERHEAD }
        val remaining = (cueTexts.size - AiBatchPlanner.FIRST_BATCH_SIZE).coerceAtLeast(0)
        val batches = 1 + ceil(remaining / batchSize.toDouble()).toInt()
        val contextTokens = batches * AiBatchPlanner.CONTEXT_LINES * 2 * 14
        val input = textTokens + contextTokens + batches * PROMPT_OVERHEAD_TOKENS_PER_BATCH
        // Non-Latin scripts tokenize less efficiently.
        val outputFactor = when (AiSubtitleModels.normalizeLanguageCode(targetLanguageCode)) {
            "he", "ar", "fa", "ru", "uk", "el", "hi", "ja", "ko", "zh" -> 1.5
            else -> 1.15
        }
        val output = ceil(textTokens * outputFactor).toInt()
        val (inPrice, outPrice) = AiSubtitleModels.pricingFor(provider, modelId)
        val cost = input / 1_000_000.0 * inPrice + output / 1_000_000.0 * outPrice
        return Estimate(cueTexts.size, input, output, cost)
    }

    fun formatUsd(value: Double): String = when {
        value <= 0.0 -> "$0.00"
        value < 0.01 -> "< $0.01"
        else -> String.format(Locale.US, "$%.2f", value)
    }
}

object AiRtlFormatter {
    private const val RLM = '\u200F'

    /** Prefixes each line with RLM so trailing punctuation renders on the correct side. */
    fun format(text: String, targetLanguageCode: String): String {
        if (!AiSubtitleModels.isRtl(targetLanguageCode)) return text
        return text.lines().joinToString("\n") { line ->
            if (line.isBlank() || line.first() == RLM) line else "$RLM$line"
        }
    }
}
