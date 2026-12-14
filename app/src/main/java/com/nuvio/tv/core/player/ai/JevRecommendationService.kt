package com.nuvio.tv.core.player.ai

import android.content.Context
import com.nuvio.tv.domain.model.CatalogRow
import com.nuvio.tv.domain.model.ContentType
import com.nuvio.tv.domain.model.LibraryEntry
import com.nuvio.tv.domain.model.MetaPreview
import com.nuvio.tv.domain.model.WatchProgress
import com.nuvio.tv.domain.model.WatchedItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

object JevRecommendationService {
    private const val ENDPOINT = "https://api.typesafe.ai/v1/systemone"
    private const val MODEL = "jev-latest"
    private const val CACHE_TTL_MS = 6L * 60L * 60L * 1000L
    private const val MAX_CANDIDATES = 45
    private const val TOP_RESULTS = 20

    private val SCORE_CRITERIA = listOf(
        "Poor fit — mismatches this viewer's taste, tone, or quality bar",
        "Weak fit — unlikely to interest this viewer",
        "Decent fit — somewhat aligned with their interests",
        "Strong fit — closely matches what they love watching",
        "Must-watch — near-perfect match for this viewer's exact taste",
    )

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    private val client = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .writeTimeout(8, TimeUnit.SECONDS)
        .build()

    private data class CacheEntry(val savedAtMs: Long, val items: List<MetaPreview>)
    private val cache = ConcurrentHashMap<String, CacheEntry>()

    fun clearCache() {
        cache.clear()
    }

    fun isConfigured(context: Context): Boolean {
        val settings = AiSubtitlePreferences.current(context)
        return settings.jevRecommendationsEnabled && settings.hasJevKey
    }

    private fun normalizeTitleKey(raw: String?): String =
        raw.orEmpty().trim().lowercase().replace(Regex("[^a-z0-9\\u0590-\\u05ff]+"), "")

    private fun postSystemOne(apiKey: String, payloadJson: String): String {
        val request = Request.Builder()
            .url(ENDPOINT)
            .addHeader("Authorization", "Bearer ${apiKey.trim()}")
            .addHeader("Content-Type", "application/json")
            .post(payloadJson.toRequestBody(jsonMediaType))
            .build()
        client.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                val msg = runCatching {
                    val obj = json.parseToJsonElement(body).jsonObject
                    (obj["error"]?.jsonObject?.get("message")?.jsonPrimitive?.content)
                        ?: obj["message"]?.jsonPrimitive?.content
                }.getOrNull()
                error(msg ?: "HTTP ${response.code}")
            }
            return body
        }
    }

    suspend fun testConnection(apiKey: String): Result<Pair<Long, Int>> = withContext(Dispatchers.IO) {
        runCatching {
            val clean = apiKey.trim()
            require(clean.isNotEmpty()) { "TypeSafe Jev API key is empty" }
            val start = System.currentTimeMillis()
            val payload = buildJsonObject {
                put("model", MODEL)
                put("state", buildJsonObject {
                    put("viewer_likes", JsonArray(listOf("Inception", "Dark", "Severance").map(::JsonPrimitive)))
                    put("candidate", buildJsonObject {
                        put("title", "Interstellar")
                        put("year", "2014")
                    })
                })
                put("questions", buildJsonObject {
                    put("fit", buildJsonObject {
                        put("type", "score")
                        put("instructions", "How strongly does Interstellar match this viewer?")
                        put("criteria", JsonArray(SCORE_CRITERIA.map(::JsonPrimitive)))
                    })
                })
            }
            val body = postSystemOne(clean, payload.toString())
            val root = json.parseToJsonElement(body).jsonObject
            val score = root["answers"]?.jsonObject?.get("fit")?.jsonObject?.get("score")?.jsonPrimitive?.doubleOrNull
                ?: error("Unexpected Jev response")
            val pct = ((score / (SCORE_CRITERIA.size - 1)).coerceIn(0.0, 1.0) * 100.0).toInt()
            (System.currentTimeMillis() - start) to pct
        }
    }

    suspend fun rankFolderToRow(
        context: Context,
        folderId: String,
        folderTitle: String,
        collectionTitle: String,
        candidates: List<MetaPreview>,
        watchedItems: List<WatchedItem>,
        watchProgress: List<WatchProgress>,
        libraryItems: List<LibraryEntry>,
        watchedMovieIds: Set<String> = emptySet(),
        watchedSeriesIds: Set<String> = emptySet(),
    ): CatalogRow? = withContext(Dispatchers.IO) {
        val settings = AiSubtitlePreferences.current(context)
        if (!settings.jevRecommendationsEnabled) return@withContext null
        val apiKey = AiSubtitlePreferences.getJevApiKey(context)?.trim().orEmpty()
        if (apiKey.isEmpty()) return@withContext null

        val watchedTitles = mutableListOf<String>()
        val watchedSeen = mutableSetOf<String>()
        val inProgressTitles = mutableListOf<String>()
        val progressSeen = mutableSetOf<String>()
        val droppedTitles = mutableListOf<String>()
        val droppedSeen = mutableSetOf<String>()
        val libraryTitles = mutableListOf<String>()
        val librarySeen = mutableSetOf<String>()
        val finishedIds = mutableSetOf<String>()

        fun pushUnique(target: MutableList<String>, seen: MutableSet<String>, title: String?, type: String?, max: Int) {
            val clean = title?.trim().orEmpty()
            if (clean.isEmpty() || clean.matches(Regex("^tt\\d+$", RegexOption.IGNORE_CASE))) return
            val key = normalizeTitleKey(clean)
            if (key.isEmpty() || !seen.add(key) || target.size >= max) return
            target.add(if (!type.isNullOrBlank()) "$clean ($type)" else clean)
        }

        watchedItems.forEach { pushUnique(watchedTitles, watchedSeen, it.title, it.contentType, 35) }
        watchProgress.forEach { wp ->
            val pct = if (wp.duration > 0L) wp.position.toDouble() / wp.duration.toDouble() else (wp.progressPercent?.toDouble() ?: 0.0) / 100.0
            if (pct >= 0.85) {
                finishedIds.add(wp.contentId.lowercase())
                pushUnique(watchedTitles, watchedSeen, wp.name, wp.contentType, 40)
            } else if (pct >= 0.15) {
                pushUnique(inProgressTitles, progressSeen, wp.name, wp.contentType, 20)
            } else if (pct > 0.01 && pct < 0.12 && wp.duration > 0L) {
                pushUnique(droppedTitles, droppedSeen, wp.name, wp.contentType, 12)
            }
        }
        libraryItems.forEach { pushUnique(libraryTitles, librarySeen, it.name, it.type, 30) }

        if (watchedTitles.isEmpty() && inProgressTitles.isEmpty() && libraryTitles.isEmpty()) {
            return@withContext null
        }

        val filtered = mutableListOf<MetaPreview>()
        val seenIds = mutableSetOf<String>()
        for (item in candidates) {
            if (filtered.size >= MAX_CANDIDATES) break
            if (item.id.isBlank() || item.id.startsWith("__placeholder")) continue
            if (!seenIds.add("${item.apiType}:${item.id}")) continue
            val lowerId = item.id.lowercase()
            val bareId = lowerId.removePrefix("tmdb:")
            if (
                lowerId in finishedIds ||
                bareId in finishedIds ||
                item.id in watchedMovieIds ||
                item.id in watchedSeriesIds ||
                normalizeTitleKey(item.name) in watchedSeen
            ) continue
            filtered.add(item)
        }
        if (filtered.size < 3) return@withContext null

        val fingerprint = "${watchedTitles.take(10).joinToString("|")}|${libraryTitles.take(8).joinToString("|")}"
        val candSig = filtered.take(12).joinToString(",") { it.id }
        val cacheKey = "$folderId::$fingerprint::$candSig"
        val now = System.currentTimeMillis()
        cache[cacheKey]?.takeIf { now - it.savedAtMs < CACHE_TTL_MS }?.let { hit ->
            return@withContext buildRow(hit.items)
        }

        val payload = buildJsonObject {
            put("model", MODEL)
            put("state", buildJsonObject {
                put("viewer_taste_profile", buildJsonObject {
                    put("watched_and_completed", JsonArray(watchedTitles.map(::JsonPrimitive)))
                    put("currently_watching", JsonArray(inProgressTitles.map(::JsonPrimitive)))
                    put("saved_to_library", JsonArray(libraryTitles.map(::JsonPrimitive)))
                    if (droppedTitles.isNotEmpty()) {
                        put("abandoned_early", JsonArray(droppedTitles.map(::JsonPrimitive)))
                    }
                })
                put("browsing_context", listOf(collectionTitle, folderTitle).filter { it.isNotBlank() }.joinToString(" / "))
                put("candidates", buildJsonArray {
                    filtered.forEachIndexed { idx, item ->
                        add(buildJsonObject {
                            put("cid", "c$idx")
                            put("title", item.name.take(100))
                            put("year", item.releaseInfo.orEmpty().take(4))
                            put("type", item.apiType)
                            item.imdbRating?.let { put("rating", it.toDouble()) }
                            if (item.genres.isNotEmpty()) put("genres", item.genres.take(4).joinToString(", "))
                            item.description?.takeIf { it.isNotBlank() }?.let { put("overview", it.take(180)) }
                        })
                    }
                })
            })
            put("questions", buildJsonObject {
                filtered.forEachIndexed { idx, item ->
                    val cid = "c$idx"
                    put(cid, buildJsonObject {
                        put("type", "score")
                        put("instructions", "Rate how much this viewer will love candidate $cid (\"${item.name.take(80)}\") based on their watch history and library.")
                        put("criteria", JsonArray(SCORE_CRITERIA.map(::JsonPrimitive)))
                    })
                }
            })
        }

        val responseBody = runCatching { postSystemOne(apiKey, payload.toString()) }.getOrNull()
            ?: return@withContext null
        val answers = runCatching {
            json.parseToJsonElement(responseBody).jsonObject["answers"]?.jsonObject
        }.getOrNull() ?: return@withContext null

        val maxIdx = (SCORE_CRITERIA.size - 1).toDouble()
        val ranked = filtered.mapIndexedNotNull { idx, item ->
            val score = answers["c$idx"]?.jsonObject?.get("score")?.jsonPrimitive?.doubleOrNull
                ?: return@mapIndexedNotNull null
            val pct = ((score / maxIdx).coerceIn(0.0, 1.0) * 100.0).toInt()
            val cleanRel = item.releaseInfo.orEmpty().replace(Regex("^★\\s*\\d+%\\s*·\\s*"), "").trim()
            val tagged = item.copy(
                releaseInfo = if (cleanRel.isNotEmpty()) "★ $pct% · $cleanRel" else "★ $pct%"
            )
            score to tagged
        }.sortedByDescending { it.first }.take(TOP_RESULTS).map { it.second }

        if (ranked.isEmpty()) return@withContext null
        cache[cacheKey] = CacheEntry(now, ranked)
        buildRow(ranked)
    }

    private fun buildRow(items: List<MetaPreview>): CatalogRow {
        val primaryType = items.firstOrNull()?.type ?: ContentType.MOVIE
        val rawType = items.firstOrNull()?.apiType ?: "movie"
        return CatalogRow(
            addonId = "jev",
            addonName = "TypeSafe Jev AI",
            addonBaseUrl = "",
            catalogId = "jev_for_you",
            catalogName = "For You (AI)",
            type = primaryType,
            rawType = rawType,
            items = items,
            isLoading = false,
            hasMore = false,
            supportsSkip = false,
        )
    }
}
