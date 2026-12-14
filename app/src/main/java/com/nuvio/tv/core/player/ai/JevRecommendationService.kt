package com.nuvio.tv.core.player.ai

import android.content.Context
import android.util.Log
import com.nuvio.tv.R
import com.nuvio.tv.domain.model.CatalogRow
import com.nuvio.tv.domain.model.ContentType
import com.nuvio.tv.domain.model.LibraryEntry
import com.nuvio.tv.domain.model.MetaPreview
import com.nuvio.tv.domain.model.WatchProgress
import com.nuvio.tv.domain.model.WatchedItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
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
import kotlin.math.roundToLong

object JevRecommendationService {
    private const val TAG = "JevRecommendation"
    private const val ENDPOINT = "https://api.typesafe.ai/v1/systemone"
    private const val MODEL = "jev-latest"
    private const val CACHE_TTL_MS = 6L * 60L * 60L * 1000L
    private const val MAX_CACHE_ENTRIES = 24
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
    private val cacheLock = Any()
    private val cache = object : LinkedHashMap<String, CacheEntry>(MAX_CACHE_ENTRIES + 4, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CacheEntry>?): Boolean =
            size > MAX_CACHE_ENTRIES
    }

    fun clearCache() {
        synchronized(cacheLock) {
            cache.clear()
        }
    }

    fun isConfigured(context: Context): Boolean {
        val settings = AiSubtitlePreferences.current(context)
        return settings.jevRecommendationsEnabled && settings.hasJevKey
    }

    private fun normalizeTitleKey(raw: String?): String =
        raw.orEmpty().trim().lowercase(Locale.ROOT).replace(Regex("[^a-z0-9\\u0590-\\u05ff]+"), "")

    private fun addNormalizedId(target: MutableSet<String>, rawId: String?) {
        val lower = rawId?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (lower.isEmpty()) return
        target.add(lower)
        target.add(lower.removePrefix("tmdb:"))
    }

    private suspend fun postSystemOne(apiKey: String, payloadJson: String): String {
        val request = Request.Builder()
            .url(ENDPOINT)
            .addHeader("Authorization", "Bearer ${apiKey.trim()}")
            .addHeader("Content-Type", "application/json")
            .post(payloadJson.toRequestBody(jsonMediaType))
            .build()
        val (code, body) = suspendCancellableCoroutine<Pair<Int, String>> { cont ->
            val call = client.newCall(request)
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
        if (code !in 200..299) {
            val msg = runCatching {
                val obj = json.parseToJsonElement(body).jsonObject
                (obj["error"]?.jsonObject?.get("message")?.jsonPrimitive?.contentOrNull)
                    ?: obj["message"]?.jsonPrimitive?.contentOrNull
            }.getOrNull()
            error(msg ?: "HTTP $code")
        }
        return body
    }

    suspend fun testConnection(apiKey: String): Result<Pair<Long, Int>> = withContext(Dispatchers.IO) {
        try {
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
            Result.success((System.currentTimeMillis() - start) to pct)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Log.w(TAG, "Jev testConnection failed: ${e.message}")
            Result.failure(e)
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

        watchedItems.forEach {
            addNormalizedId(finishedIds, it.contentId)
            pushUnique(watchedTitles, watchedSeen, it.title, it.contentType, 35)
        }
        watchedMovieIds.forEach { addNormalizedId(finishedIds, it) }
        watchedSeriesIds.forEach { addNormalizedId(finishedIds, it) }
        watchProgress.forEach { wp ->
            val pct = if (wp.duration > 0L) wp.position.toDouble() / wp.duration.toDouble() else (wp.progressPercent?.toDouble() ?: 0.0) / 100.0
            if (pct >= 0.85) {
                addNormalizedId(finishedIds, wp.contentId)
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
            val lowerId = item.id.trim().lowercase(Locale.ROOT)
            val bareId = lowerId.removePrefix("tmdb:")
            if (
                lowerId in finishedIds ||
                bareId in finishedIds ||
                normalizeTitleKey(item.name) in watchedSeen
            ) continue
            filtered.add(item)
        }
        if (filtered.size < 3) return@withContext null

        val fingerprint = "${watchedTitles.take(10).joinToString("|")}|${libraryTitles.take(8).joinToString("|")}"
        val candSig = filtered.take(12).joinToString(",") { it.id }
        val cacheKey = "$folderId::$fingerprint::$candSig"
        val now = System.currentTimeMillis()
        val cached = synchronized(cacheLock) {
            cache[cacheKey]?.takeIf { now - it.savedAtMs < CACHE_TTL_MS }
        }
        if (cached != null) {
            return@withContext buildRow(context, cached.items)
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
                            item.imdbRating?.let { rating ->
                                put("rating", (rating * 10.0).roundToLong() / 10.0)
                            }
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

        val responseBody = try {
            postSystemOne(apiKey, payload.toString())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Log.w(TAG, "Jev ranking request failed for folder '$folderId': ${e.message}")
            return@withContext null
        }
        val answers = try {
            json.parseToJsonElement(responseBody).jsonObject["answers"]?.jsonObject
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Log.w(TAG, "Jev response parse failed for folder '$folderId': ${e.message}")
            return@withContext null
        } ?: return@withContext null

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
        synchronized(cacheLock) {
            cache[cacheKey] = CacheEntry(now, ranked)
        }
        buildRow(context, ranked)
    }

    private fun buildRow(context: Context, items: List<MetaPreview>): CatalogRow {
        val distinctTypes = items.map { it.apiType.lowercase(Locale.ROOT) }.distinct()
        val isMixed = distinctTypes.size > 1
        val primaryType = if (isMixed) ContentType.UNKNOWN else (items.firstOrNull()?.type ?: ContentType.MOVIE)
        val rawType = if (isMixed) "mixed" else (items.firstOrNull()?.apiType ?: "movie")
        val addonBaseUrl = items.firstNotNullOfOrNull { it.sourceAddonBaseUrl?.takeIf { url -> url.isNotBlank() } }.orEmpty()
        val rowTitle = runCatching { context.getString(R.string.jev_for_you_row_title) }
            .getOrDefault("For You (AI)")
        return CatalogRow(
            addonId = "jev",
            addonName = "TypeSafe Jev AI",
            addonBaseUrl = addonBaseUrl,
            catalogId = "jev_for_you",
            catalogName = rowTitle,
            type = primaryType,
            rawType = rawType,
            items = items,
            isLoading = false,
            hasMore = false,
            supportsSkip = false,
        )
    }
}
