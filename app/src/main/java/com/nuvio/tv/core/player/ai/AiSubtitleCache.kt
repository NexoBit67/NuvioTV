package com.nuvio.tv.core.player.ai

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.security.MessageDigest
import java.util.Locale

/** One source subtitle cue. */
data class AiSourceCue(val startMs: Long, val endMs: Long, val text: String) {
    val key: String get() = "$startMs:$endMs:${text.hashCode()}"
}

@Serializable
private data class AiCacheFile(
    val version: Int = 1,
    val target: String,
    val model: String,
    val translations: Map<String, String> = emptyMap(),
)

/**
 * Device-local translation cache (`files/ai_subtitle_cache`). Keyed by subtitle identity + target
 * language + model; values map cue timing keys to translated text, so partial runs resume at no cost.
 * Bounded LRU by file count and total size.
 */
class AiSubtitleCache(private val directory: File) {
    private val json = Json { ignoreUnknownKeys = true }

    constructor(context: Context) : this(File(context.applicationContext.filesDir, DIR_NAME))

    fun cacheKey(sourceIdentity: String, targetLanguage: String, modelId: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("$sourceIdentity|$targetLanguage|$modelId".toByteArray(Charsets.UTF_8))
        return digest.take(16).joinToString("") { String.format(Locale.US, "%02x", it) }
    }

    @Synchronized
    fun load(key: String): MutableMap<String, String> {
        val file = File(directory, "$key.json")
        if (!file.exists()) return mutableMapOf()
        return runCatching {
            file.setLastModified(System.currentTimeMillis())
            json.decodeFromString(AiCacheFile.serializer(), file.readText(Charsets.UTF_8))
                .translations.toMutableMap()
        }.getOrElse { mutableMapOf() }
    }

    @Synchronized
    fun save(key: String, target: String, model: String, translations: Map<String, String>) {
        if (translations.isEmpty()) return
        directory.mkdirs()
        val file = File(directory, "$key.json")
        val tmp = File(directory, "$key.json.tmp")
        tmp.writeText(
            json.encodeToString(AiCacheFile.serializer(), AiCacheFile(1, target, model, translations)),
            Charsets.UTF_8
        )
        if (!tmp.renameTo(file)) {
            file.delete()
            if (!tmp.renameTo(file)) {
                tmp.delete()
            }
        }
        trim()
    }

    @Synchronized
    fun clear(): Int {
        val files = directory.listFiles().orEmpty()
        var clearedJson = 0
        files.forEach { file ->
            if (file.name.endsWith(".json")) clearedJson++
            file.delete()
        }
        return clearedJson
    }

    @Synchronized
    fun sizeBytes(): Long = directory.listFiles().orEmpty().sumOf { it.length() }

    private fun trim() {
        val files = directory.listFiles { f -> f.name.endsWith(".json") }.orEmpty()
            .sortedByDescending { it.lastModified() }
        var total = 0L
        files.forEachIndexed { index, file ->
            total += file.length()
            if (index >= MAX_FILES || total > MAX_BYTES) file.delete()
        }
    }

    companion object {
        const val DIR_NAME = "ai_subtitle_cache"
        const val MAX_FILES = 30
        const val MAX_BYTES = 8L * 1024 * 1024
    }
}

/** Pure batch-ordering logic shared by full and windowed modes. */
object AiBatchPlanner {
    const val FIRST_BATCH_SIZE = 8
    const val BATCH_SIZE = 48
    const val MAX_CONCURRENCY = 4
    const val CONTEXT_LINES = 3
    const val LOOKBACK_MS = 2_000L
    const val WINDOW_MS = 3 * 60_000L

    data class Batch(val indices: List<Int>, val contextIndices: List<Int>)

    /**
     * Orders untranslated cues starting at the playhead: a small first batch so subtitles appear fast,
     * then larger batches forward. In FULL mode the cues before the playhead follow at the end.
     * In WINDOWED mode only cues within [windowMs] ahead of the playhead are planned.
     */
    fun plan(
        cues: List<AiSourceCue>,
        isDone: (Int) -> Boolean,
        positionMs: Long,
        mode: AiTranslationMode,
        windowMs: Long = WINDOW_MS,
    ): List<Batch> {
        if (cues.isEmpty()) return emptyList()
        val startIndex = cues.indexOfFirst { it.endMs >= positionMs - LOOKBACK_MS }.let { if (it < 0) cues.size else it }
        val forward = (startIndex until cues.size).filter { i ->
            mode == AiTranslationMode.FULL || cues[i].startMs <= positionMs + windowMs
        }
        val backward = if (mode == AiTranslationMode.FULL) (0 until startIndex).toList() else emptyList()
        val ordered = (forward + backward).filterNot(isDone).filter { cues[it].text.isNotBlank() }
        if (ordered.isEmpty()) return emptyList()

        val batches = mutableListOf<Batch>()
        var cursor = 0
        // Replanning after each group must not turn every batch into a startup batch.
        // A seek into untranslated dialogue gets a quick start again.
        var first = ordered.first() == startIndex
        while (cursor < ordered.size) {
            val size = if (first) FIRST_BATCH_SIZE else BATCH_SIZE
            val chunk = mutableListOf<Int>()
            // Keep each batch contiguous so the model sees consecutive dialogue.
            while (cursor < ordered.size && chunk.size < size) {
                val next = ordered[cursor]
                if (chunk.isNotEmpty() && next != chunk.last() + 1) break
                chunk += next
                cursor++
            }
            val firstIndex = chunk.first()
            val context = ((firstIndex - CONTEXT_LINES).coerceAtLeast(0) until firstIndex).toList()
            batches += Batch(chunk, context)
            first = false
        }
        return batches
    }

    /**
     * Start a bounded group concurrently. Commit in playhead order on the caller coroutine
     * so only one writer touches the cache and player, even if replies arrive out of order.
     * Keep successful work if another request fails, then replan from the new playhead.
     */
    internal suspend fun translateNextGroup(
        batches: List<Batch>,
        concurrency: Int,
        translate: suspend (Batch) -> List<String>,
        commit: suspend (Batch, List<String>) -> Unit,
    ) = coroutineScope {
        val requests = batches.take(concurrency.coerceIn(1, MAX_CONCURRENCY)).map { batch ->
            batch to async {
                try {
                    Result.success(translate(batch))
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Result.failure(e)
                }
            }
        }
        var failure: Throwable? = null
        for ((batch, request) in requests) {
            val result = request.await()
            val lines = result.getOrNull()
            if (lines != null) commit(batch, lines)
            else if (failure == null) failure = result.exceptionOrNull()
        }
        failure?.let { throw it }
        Unit
    }

    /** Builds an SRT document, using translated text where available. */
    fun buildSrt(
        cues: List<AiSourceCue>,
        translated: Map<String, String>,
        includeUntranslated: Boolean = false,
        transform: (String) -> String = { it },
    ): String {
        val sb = StringBuilder()
        var n = 1
        for (cue in cues) {
            val text = translated[cue.key] ?: if (includeUntranslated) cue.text else null
            if (text.isNullOrBlank()) continue
            sb.append(n++).append('\n')
                .append(srtTime(cue.startMs)).append(" --> ").append(srtTime(cue.endMs)).append('\n')
                .append(transform(text).trim()).append("\n\n")
        }
        return sb.toString()
    }

    fun srtTime(ms: Long): String {
        val v = ms.coerceAtLeast(0)
        return String.format(Locale.US, "%02d:%02d:%02d,%03d", v / 3_600_000, v / 60_000 % 60, v / 1_000 % 60, v % 1_000)
    }

    /** Strips ASS override tags / basic HTML so the model receives plain dialogue. */
    fun cleanCueText(raw: String): String = raw
        .replace(Regex("\\{\\\\[^}]*\\}"), "")
        .replace(Regex("</?(i|b|u|font)[^>]*>", RegexOption.IGNORE_CASE), "")
        .replace("\\N", "\n").replace("\\n", "\n")
        .replace("\r", "")
        .lines().joinToString("\n") { it.trim() }
        .trim()
}
