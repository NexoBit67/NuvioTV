package com.nuvio.tv.core.player.ai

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
        AiModelPreset(AiProvider.GEMINI, "gemini-2.5-flash-lite", "Gemini 2.5 Flash-Lite", 0.10, 0.40),
        AiModelPreset(AiProvider.GEMINI, "gemini-2.5-flash", "Gemini 2.5 Flash", 0.30, 2.50),
        AiModelPreset(AiProvider.GEMINI, "gemini-2.5-pro", "Gemini 2.5 Pro", 1.25, 10.0),
        AiModelPreset(AiProvider.OPENAI, "gpt-4.1-nano", "GPT-4.1 nano", 0.10, 0.40),
        AiModelPreset(AiProvider.OPENAI, "gpt-4o-mini", "GPT-4o mini", 0.15, 0.60),
        AiModelPreset(AiProvider.OPENAI, "gpt-4.1-mini", "GPT-4.1 mini", 0.40, 1.60),
        AiModelPreset(AiProvider.OPENAI, "gpt-4.1", "GPT-4.1", 2.0, 8.0),
        AiModelPreset(AiProvider.ANTHROPIC, "claude-3-5-haiku-latest", "Claude 3.5 Haiku", 0.80, 4.0),
        AiModelPreset(AiProvider.ANTHROPIC, "claude-sonnet-4-0", "Claude Sonnet 4", 3.0, 15.0),
        AiModelPreset(AiProvider.OPENROUTER, "google/gemini-2.5-flash-lite", "Gemini 2.5 Flash-Lite", 0.10, 0.40),
        AiModelPreset(AiProvider.OPENROUTER, "openai/gpt-4o-mini", "GPT-4o mini", 0.15, 0.60),
        AiModelPreset(AiProvider.OPENROUTER, "anthropic/claude-3.5-haiku", "Claude 3.5 Haiku", 0.80, 4.0),
        AiModelPreset(AiProvider.OPENROUTER, "deepseek/deepseek-chat", "DeepSeek V3", 0.30, 0.90),
    )

    fun presetsFor(provider: AiProvider): List<AiModelPreset> = presets.filter { it.provider == provider }

    fun defaultModelFor(provider: AiProvider): String = presetsFor(provider).firstOrNull()?.id ?: ""

    fun findPreset(provider: AiProvider, modelId: String): AiModelPreset? =
        presets.firstOrNull { it.provider == provider && it.id == modelId }

    /** Unknown/custom models are priced like a mid-tier model so the estimate errs high. */
    fun pricingFor(provider: AiProvider, modelId: String): Pair<Double, Double> {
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
    const val DEFAULT_BATCH_SIZE = 42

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
        val batches = ceil(cueTexts.size / batchSize.toDouble()).toInt()
        // Context lines (3 per batch) are re-sent as input.
        val contextTokens = batches * 3 * 14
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
