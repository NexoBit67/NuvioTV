@file:OptIn(androidx.media3.common.util.UnstableApi::class)

package com.nuvio.tv.ui.screens.player

import android.util.Log
import androidx.media3.common.C
import com.nuvio.tv.R
import com.nuvio.tv.core.player.ai.AiBatchPlanner
import com.nuvio.tv.core.player.ai.AiClientConfig
import com.nuvio.tv.core.player.ai.AiCostEstimator
import com.nuvio.tv.core.player.ai.AiProvider
import com.nuvio.tv.core.player.ai.AiRtlFormatter
import com.nuvio.tv.core.player.ai.AiSourceCue
import com.nuvio.tv.core.player.ai.AiSubtitleCache
import com.nuvio.tv.core.player.ai.AiSubtitleCloudUploader
import com.nuvio.tv.core.player.ai.AiSubtitleModels
import com.nuvio.tv.core.player.ai.AiSubtitlePreferences
import com.nuvio.tv.core.player.ai.AiTargetLanguage
import com.nuvio.tv.core.player.ai.AiTranslationClient
import com.nuvio.tv.core.player.ai.AiTranslationException
import com.nuvio.tv.core.player.ai.AiTranslationMode
import com.nuvio.tv.core.player.ai.AiTranslationRequest
import com.nuvio.tv.domain.model.Subtitle
import com.nuvio.tv.ui.screens.player.autosync.AutoSyncSubtitleCueParser
import com.nuvio.tv.ui.screens.player.autosync.EmbeddedSubtitleCueStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

/** Subtitle highlighted when the user chose AI Translate. */
internal sealed class AiSubtitleSource {
    data class Addon(val subtitle: Subtitle) : AiSubtitleSource()
    data class Internal(val track: TrackInfo) : AiSubtitleSource()

    val identity: String
        get() = when (this) {
            is Addon -> "addon:${subtitle.url}"
            is Internal -> "internal:${track.trackId ?: track.index}:${track.language}:${track.name}"
        }
    val languageHint: String?
        get() = when (this) {
            is Addon -> subtitle.lang
            is Internal -> track.language
        }
}

internal data class AiTranslationPlan(
    val source: AiSubtitleSource,
    val sourceIdentity: String,
    val cues: List<AiSourceCue>,
    /** Embedded tracks keep growing while Media3 demuxes ahead; cues are re-read during playback. */
    val isLiveEmbedded: Boolean,
    val target: AiTargetLanguage,
    val provider: AiProvider,
    val modelId: String,
    val mode: AiTranslationMode,
    val cacheKey: String,
    val totalCues: Int,
    val cachedCues: Int,
    val estimate: AiCostEstimator.Estimate,
    val isApproximate: Boolean,
    val contentId: String?,
    val contentType: String?,
    val season: Int?,
    val episode: Int?,
    val contentName: String?,
    val episodeTitle: String?,
    val streamUrl: String,
)

internal sealed class AiAnalyzeResult {
    data class Ready(val plan: AiTranslationPlan) : AiAnalyzeResult()
    data object NotConfigured : AiAnalyzeResult()
    data object BitmapUnsupported : AiAnalyzeResult()
    data object EmbeddedNeedsExoPlayer : AiAnalyzeResult()
    data object EmbeddedNotReady : AiAnalyzeResult()
    data class Failed(val message: String) : AiAnalyzeResult()
}

internal data class AiSubtitleStatus(
    val sourceIdentity: String,
    val translated: Int,
    val total: Int,
    val running: Boolean,
    val error: String? = null,
)

/** Single active AI translation session (there is only one player at a time). */
internal object AiSubtitleSession {
    private val _status = MutableStateFlow<AiSubtitleStatus?>(null)
    val status: StateFlow<AiSubtitleStatus?> = _status.asStateFlow()

    @Volatile internal var job: Job? = null
    @Volatile internal var syntheticUrl: String? = null
    @Volatile internal var mpvTrackId: Int? = null
    @Volatile internal var mpvTempDir: File? = null
    private var counter = 0

    fun nextSessionId(): Int = ++counter

    fun update(transform: (AiSubtitleStatus?) -> AiSubtitleStatus?) = _status.update(transform)

    fun stop() {
        job?.cancel()
        job = null
        syntheticUrl = null
        mpvTrackId = null
        _status.value = null
        mpvTempDir?.let { dir ->
            runCatching { cleanupMpvAiTempFiles(dir, keepName = null) }
        }
    }

    fun isTranslatedSubtitle(subtitle: Subtitle?): Boolean =
        subtitle != null && subtitle.url.startsWith(SYNTHETIC_SCHEME)

    const val SYNTHETIC_SCHEME = "ai-subtitle://"
}

private const val AI_TAG = "AiSubtitles"
private val aiClient by lazy { AiTranslationClient() }

private val BITMAP_CODEC_MARKERS = listOf("pgs", "hdmv", "vobsub", "dvd_sub", "dvdsub", "dvb", "bitmap", "image")

internal fun TrackInfo.isBitmapSubtitle(): Boolean {
    val haystack = "${codec.orEmpty()} ${name}".lowercase(Locale.ROOT)
    return BITMAP_CODEC_MARKERS.any { haystack.contains(it) }
}

private fun cleanupMpvAiTempFiles(dir: File, keepName: String?) {
    dir.listFiles { f ->
        f.name.startsWith("ai_ai-") && (f.name.endsWith(".srt") || f.name.endsWith(".srt.tmp")) && f.name != keepName
    }.orEmpty().forEach { it.delete() }
}

/** Loads the source cues, subtracts cached translations and estimates the cost. */
internal suspend fun PlayerRuntimeController.analyzeAiSubtitleTranslation(
    source: AiSubtitleSource,
): AiAnalyzeResult {
    val settings = AiSubtitlePreferences.current(context)
    if (!settings.isReady) return AiAnalyzeResult.NotConfigured

    val target = AiSubtitleModels.resolveTargetLanguage(
        settings.targetLanguage,
        currentPlayerSettingsForReport.subtitleStyle.preferredLanguage
    )

    val (cues, live) = try {
        when (source) {
            is AiSubtitleSource.Addon -> loadAddonCues(source.subtitle) to false
            is AiSubtitleSource.Internal -> {
                if (source.track.isBitmapSubtitle()) return AiAnalyzeResult.BitmapUnsupported
                if (isUsingMpvEngine()) return AiAnalyzeResult.EmbeddedNeedsExoPlayer
                val embedded = loadEmbeddedCues(source.track)
                if (embedded.isEmpty()) return AiAnalyzeResult.EmbeddedNotReady
                embedded to true
            }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        return AiAnalyzeResult.Failed(e.message ?: e.javaClass.simpleName)
    }
    if (cues.isEmpty()) return AiAnalyzeResult.Failed("No text cues found")

    val cache = AiSubtitleCache(context)
    val cacheKey = cache.cacheKey(source.identity + "|" + currentStreamUrl.takeIf { live }.orEmpty(), target.code, settings.modelId)
    val cached = withContext(Dispatchers.IO) { cache.load(cacheKey) }
    val pendingTexts = cues.filter { cached[it.key] == null }.map { it.text }

    // For live embedded tracks only part of the file has been demuxed: extrapolate to the duration.
    var estimateTexts = pendingTexts
    var approximate = false
    var totalCues = cues.size
    if (live) {
        val durationMs = _playbackTimeline.value.duration.takeIf { it > 0 } ?: 0L
        val coveredMs = (cues.last().endMs - cues.first().startMs).coerceAtLeast(60_000L)
        if (durationMs > coveredMs) {
            val factor = durationMs.toDouble() / coveredMs
            totalCues = (cues.size * factor).toInt().coerceAtLeast(cues.size)
            val avg = pendingTexts.ifEmpty { cues.map { it.text } }
            estimateTexts = List((totalCues - cached.size).coerceAtLeast(0)) { avg[it % avg.size] }
            approximate = true
        }
    }
    val estimate = AiCostEstimator.estimate(estimateTexts, settings.provider, settings.modelId, target.code)
    val capturedStreamUrl = currentStreamUrl
    val capturedContentId = contentId
    val capturedContentType = contentType
    val capturedSeason = currentSeason
    val capturedEpisode = currentEpisode
    val capturedContentName = _uiState.value.contentName ?: contentName
    val capturedEpisodeTitle = currentEpisodeTitle ?: _uiState.value.currentEpisodeTitle
    return AiAnalyzeResult.Ready(
        AiTranslationPlan(
            source = source,
            sourceIdentity = source.identity,
            cues = cues,
            isLiveEmbedded = live,
            target = target,
            provider = settings.provider,
            modelId = settings.modelId,
            mode = settings.mode,
            cacheKey = cacheKey,
            totalCues = totalCues,
            cachedCues = cues.count { cached[it.key] != null },
            estimate = estimate,
            isApproximate = approximate,
            contentId = capturedContentId,
            contentType = capturedContentType,
            season = capturedSeason,
            episode = capturedEpisode,
            contentName = capturedContentName,
            episodeTitle = capturedEpisodeTitle,
            streamUrl = capturedStreamUrl,
        )
    )
}

private suspend fun PlayerRuntimeController.loadAddonCues(subtitle: Subtitle): List<AiSourceCue> {
    val raw = downloadSubtitleBody(subtitle.url, subtitle.lang, subtitle.headers)
    return withContext(Dispatchers.Default) {
        val parsed = AutoSyncSubtitleCueParser.parse(raw, subtitle.url)
            .ifEmpty { PlayerSubtitleCueParser.parseFromText(raw, subtitle.url) }
        parsed.toAiCues()
    }
}

private fun PlayerRuntimeController.loadEmbeddedCues(track: TrackInfo): List<AiSourceCue> {
    val candidates = EmbeddedSubtitleCueStore.candidateTracks(currentStreamUrl, track.language)
    if (candidates.isEmpty()) return emptyList()
    val byId = track.trackId?.let { id -> candidates.filter { it.key == "media3:$id" || it.key.endsWith(":$id") } }.orEmpty()
    val chosen = byId.ifEmpty {
        val lang = AiSubtitleModels.normalizeLanguageCode(track.language)
        candidates.filter { lang != null && AiSubtitleModels.normalizeLanguageCode(it.language) == lang }
    }.ifEmpty { if (candidates.map { it.key }.distinct().size == 1) candidates else emptyList() }
    // Merge all retained generations (seeks start new generations) for that track key.
    val key = chosen.firstOrNull()?.key ?: return emptyList()
    return candidates.filter { it.key == key }.flatMap { it.cues }.toAiCues()
}

private fun List<SubtitleSyncCue>.toAiCues(): List<AiSourceCue> =
    asSequence()
        .map { AiSourceCue(it.startTimeMs, it.endTimeMs.coerceAtLeast(it.startTimeMs + 1), AiBatchPlanner.cleanCueText(it.text)) }
        .filter { it.text.isNotBlank() }
        .distinctBy { "${it.startMs}:${it.endMs}:${it.text}" }
        .sortedBy { it.startMs }
        .toList()

/** Starts translating [plan] and injects the result into the active engine progressively. */
internal fun PlayerRuntimeController.startAiSubtitleTranslation(plan: AiTranslationPlan) {
    AiSubtitleSession.stop()
    val settings = AiSubtitlePreferences.current(context)
    val apiKey = AiSubtitlePreferences.getApiKey(context, plan.provider)
    val baseUrl = if (plan.provider == AiProvider.CUSTOM) settings.customBaseUrl else plan.provider.defaultBaseUrl
    if (apiKey.isNullOrBlank() || baseUrl.isBlank()) {
        AiSubtitleSession.update {
            AiSubtitleStatus(
                sourceIdentity = plan.sourceIdentity,
                translated = 0,
                total = plan.totalCues,
                running = false,
                error = context.getString(R.string.ai_sub_api_key_unreadable),
            )
        }
        return
    }
    val config = AiClientConfig(
        provider = plan.provider,
        apiKey = apiKey,
        modelId = plan.modelId,
        baseUrl = baseUrl,
    )
    val sessionId = AiSubtitleSession.nextSessionId()
    val syntheticUrl = "${AiSubtitleSession.SYNTHETIC_SCHEME}${plan.cacheKey}-$sessionId.srt"
    val synthetic = Subtitle(
        id = "ai-$sessionId",
        url = syntheticUrl,
        lang = plan.target.code,
        addonName = "AI",
        addonLogo = null,
        label = "AI · ${plan.target.nativeName}",
    )
    AiSubtitleSession.syntheticUrl = syntheticUrl
    val subtitlesDir = File(context.cacheDir, "subtitles")
    AiSubtitleSession.mpvTempDir = subtitlesDir
    val cache = AiSubtitleCache(context)
    val titleHint = listOfNotNull(
        plan.contentName?.takeIf { it.isNotBlank() },
        plan.episodeTitle?.takeIf { it.isNotBlank() } ?: _uiState.value.title.takeIf { it.isNotBlank() }
    ).distinct().joinToString(" – ")

    AiSubtitleSession.job = scope.launch {
        withContext(Dispatchers.IO) {
            runCatching { cleanupMpvAiTempFiles(subtitlesDir, keepName = null) }
        }
        val translated = withContext(Dispatchers.IO) { cache.load(plan.cacheKey) }
        var cues = plan.cues
        var published = false
        var lastPublishAt = 0L
        var dirty = false
        var lastUploadedCount = 0
        var cloudUploadJob: Job? = null

        fun publishStatus(running: Boolean, error: String? = null) {
            val total = if (plan.isLiveEmbedded) plan.totalCues.coerceAtLeast(cues.size) else cues.size
            AiSubtitleSession.update {
                AiSubtitleStatus(plan.sourceIdentity, cues.count { translated[it.key] != null }, total, running, error)
            }
        }

        suspend fun publish(force: Boolean) {
            if (translated.isEmpty()) return
            val now = System.currentTimeMillis()
            val minGap = if (isUsingMpvEngine()) 4_000L else 0L
            if (!force && published && now - lastPublishAt < minGap) { dirty = true; return }
            val ok = applyAiTranslatedSubtitle(synthetic, cues, translated, plan.target.code, firstTime = !published)
            if (ok) { published = true; lastPublishAt = now; dirty = false }
        }

        fun stillSelected(): Boolean =
            currentStreamUrl == plan.streamUrl &&
                (!published || _uiState.value.selectedAddonSubtitle?.url == syntheticUrl)

        fun triggerCloudUpload() {
            val snapshotCues = cues
            val snapshotTranslated = translated.toMap()
            if (snapshotTranslated.isEmpty() || snapshotTranslated.size <= lastUploadedCount) return
            lastUploadedCount = snapshotTranslated.size
            val total = if (plan.isLiveEmbedded) plan.totalCues.coerceAtLeast(snapshotCues.size) else snapshotCues.size
            val previousJob = cloudUploadJob
            cloudUploadJob = scope.launch {
                previousJob?.join()
                AiSubtitleCloudUploader.uploadIfEnabled(
                    context = context,
                    mediaId = plan.contentId,
                    contentType = plan.contentType,
                    season = plan.season,
                    episode = plan.episode,
                    targetLanguage = plan.target,
                    sourceKey = plan.sourceIdentity,
                    modelId = plan.modelId,
                    title = titleHint,
                    cues = snapshotCues,
                    translated = snapshotTranslated,
                    totalCount = total,
                )
            }
        }

        try {
            publishStatus(running = true)
            if (translated.isNotEmpty() && stillSelected()) publish(force = true)

            var consecutiveErrors = 0
            var concurrency = AiBatchPlanner.MAX_CONCURRENCY
            while (isActive && stillSelected()) {
                if (plan.isLiveEmbedded) {
                    val fresh = loadEmbeddedCues((plan.source as AiSubtitleSource.Internal).track)
                    val existingKeys = cues.mapTo(HashSet(cues.size)) { it.key }
                    if (fresh.any { it.key !in existingKeys }) {
                        cues = (cues + fresh).distinctBy { it.key }.sortedBy { it.startMs }
                    }
                }
                val positionMs = currentPlaybackPositionMs() ?: 0L
                val isDone: (Int) -> Boolean = { translated[cues[it].key] != null }
                val batches = AiBatchPlanner.plan(cues, isDone, positionMs, plan.mode)
                val nextBatch = batches.firstOrNull()
                val shouldWait = nextBatch == null || (
                    plan.mode == AiTranslationMode.WINDOWED &&
                        cues[nextBatch.indices.first()].startMs > positionMs + WINDOW_PREFETCH_MS
                    )
                if (shouldWait) {
                    if (dirty && stillSelected()) publish(force = true)
                    triggerCloudUpload()
                    if (!plan.isLiveEmbedded && plan.mode == AiTranslationMode.FULL && nextBatch == null) {
                        publishStatus(running = false)
                        break
                    }
                    publishStatus(running = false)
                    delay(IDLE_POLL_MS)
                    continue
                }
                publishStatus(running = true)
                try {
                    val snapshot = cues
                    AiBatchPlanner.translateNextGroup(
                        batches = batches,
                        concurrency = concurrency,
                        translate = { batch ->
                            val after = batch.indices.last() + 1
                            val following = snapshot.subList(after, minOf(snapshot.size, after + AiBatchPlanner.CONTEXT_LINES))
                            aiClient.translate(
                                config,
                                AiTranslationRequest(
                                    lines = batch.indices.map { snapshot[it].text },
                                    contextLines = batch.contextIndices.map { snapshot[it].text },
                                    targetLanguage = plan.target,
                                    sourceLanguageHint = plan.source.languageHint,
                                    titleHint = titleHint,
                                    followingContext = following.map { it.text },
                                )
                            )
                        },
                        commit = { batch, lines ->
                            if (!stillSelected()) throw CancellationException("Subtitle changed")
                            batch.indices.forEachIndexed { i, cueIndex ->
                                translated[snapshot[cueIndex].key] = lines[i].trim()
                            }
                            publish(force = false)
                            publishStatus(running = true)
                            withContext(Dispatchers.IO) {
                                runCatching { cache.save(plan.cacheKey, plan.target.code, plan.modelId, translated) }
                            }
                        },
                    )
                    consecutiveErrors = 0
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // Back off to one request after a failed group, including provider rate limits.
                    concurrency = 1
                    val code = (e as? AiTranslationException)?.httpCode
                    val permanent = code != null && code in 400..499 && code != 408 && code != 429
                    consecutiveErrors = if (permanent) MAX_CONSECUTIVE_ERRORS else consecutiveErrors + 1
                    Log.w(AI_TAG, "AI translation batch failed: ${e.message}")
                    publishStatus(running = consecutiveErrors < MAX_CONSECUTIVE_ERRORS, error = e.message)
                    if (consecutiveErrors >= MAX_CONSECUTIVE_ERRORS) break
                    delay(ERROR_BACKOFF_MS * consecutiveErrors)
                }
            }
            if (dirty && stillSelected()) publish(force = true)
        } finally {
            triggerCloudUpload()
        }
    }
}

/** Pushes the current translation into ExoPlayer (sidecar SubtitleView) or mpv (external SRT track). */
private suspend fun PlayerRuntimeController.applyAiTranslatedSubtitle(
    synthetic: Subtitle,
    cues: List<AiSourceCue>,
    translated: Map<String, String>,
    targetCode: String,
    firstTime: Boolean,
): Boolean {
    if (isUsingMpvEngine()) {
        val path = withContext(Dispatchers.IO) {
            val srt = AiBatchPlanner.buildSrt(cues, translated) { AiRtlFormatter.format(it, targetCode) }
            val dir = File(context.cacheDir, "subtitles").also { it.mkdirs() }
            AiSubtitleSession.mpvTempDir = dir
            val fileName = "ai_${synthetic.id}.srt"
            cleanupMpvAiTempFiles(dir, keepName = fileName)
            val tmp = File(dir, "$fileName.tmp")
            val file = File(dir, fileName)
            tmp.writeText(srt, Charsets.UTF_8)
            if (!tmp.renameTo(file)) {
                file.delete()
                if (!tmp.renameTo(file)) {
                    tmp.copyTo(file, overwrite = true)
                    tmp.delete()
                }
            }
            file.absolutePath
        }
        val view = mpvView ?: return false
        val newId = view.replaceExternalSubtitle(
            path = path,
            title = synthetic.label,
            language = PlayerSubtitleUtils.normalizeLanguageCode(synthetic.lang),
            replaceTrackId = AiSubtitleSession.mpvTrackId,
        ) ?: return false
        AiSubtitleSession.mpvTrackId = newId
        if (firstTime) {
            _uiState.update { it.copy(selectedAddonSubtitle = synthetic, selectedSubtitleTrackIndex = -1) }
        }
        return true
    }

    val parsed = withContext(Dispatchers.Default) {
        val srt = AiBatchPlanner.buildSrt(cues, translated)
        parseSidecarTimedCuesRobust(srt, synthetic.url).cues
    }
    if (parsed.isEmpty()) return false
    if (firstTime) {
        stopSidecarAddonSubtitle(clearView = true)
        _exoPlayer?.let { player ->
            player.trackSelectionParameters = player.trackSelectionParameters
                .buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                .build()
        }
        _uiState.update { it.copy(selectedAddonSubtitle = synthetic, selectedSubtitleTrackIndex = -1) }
        return startSidecarAddonSubtitle(synthetic, preParsedCues = parsed)
    }
    return commitPreparedSidecarSubtitle(
        expectedCurrentUrl = synthetic.url,
        newUrl = synthetic.url,
        cues = parsed,
    )
}

internal fun clearAiSubtitleCache(context: android.content.Context): Int = AiSubtitleCache(context).clear()

private const val WINDOW_PREFETCH_MS = 75_000L
private const val IDLE_POLL_MS = 2_000L
private const val ERROR_BACKOFF_MS = 3_000L
private const val MAX_CONSECUTIVE_ERRORS = 4
