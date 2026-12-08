@file:OptIn(androidx.media3.common.util.UnstableApi::class)

package com.nuvio.tv.ui.screens.player

import android.util.Log
import androidx.media3.common.C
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
import com.nuvio.tv.core.player.ai.AiTranslationMode
import com.nuvio.tv.core.player.ai.AiTranslationRequest
import com.nuvio.tv.domain.model.Subtitle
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

/** What the user long-pressed in the subtitle picker. */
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
    private var counter = 0

    fun nextSessionId(): Int = ++counter

    fun update(transform: (AiSubtitleStatus?) -> AiSubtitleStatus?) = _status.update(transform)

    fun stop() {
        job?.cancel()
        job = null
        syntheticUrl = null
        mpvTrackId = null
        _status.value = null
    }

    fun isTranslatedSubtitle(subtitle: Subtitle?): Boolean =
        subtitle != null && subtitle.url.startsWith(SYNTHETIC_SCHEME)

    const val SYNTHETIC_SCHEME = "ai-subtitle://"
}

private const val AI_TAG = "AiSubtitles"
private val aiClient by lazy { AiTranslationClient() }

private val BITMAP_CODEC_MARKERS = listOf("pgs", "hdmv", "vobsub", "dvd_sub", "dvdsub", "dvb", "bitmap", "image")

internal fun TrackInfo.isBitmapSubtitle(): Boolean {
    val haystack = "${codec.orEmpty()} ${name}".lowercase()
    return BITMAP_CODEC_MARKERS.any { haystack.contains(it) }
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
        )
    )
}

private suspend fun PlayerRuntimeController.loadAddonCues(subtitle: Subtitle): List<AiSourceCue> {
    val raw = downloadSubtitleBody(subtitle.url, subtitle.lang, subtitle.headers)
    return withContext(Dispatchers.Default) {
        PlayerSubtitleCueParser.parseFromText(raw, subtitle.url).toAiCues()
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
        .distinctBy { it.key + it.text }
        .sortedBy { it.startMs }
        .toList()

/** Starts translating [plan] and injects the result into the active engine progressively. */
internal fun PlayerRuntimeController.startAiSubtitleTranslation(plan: AiTranslationPlan) {
    AiSubtitleSession.stop()
    val settings = AiSubtitlePreferences.current(context)
    val apiKey = AiSubtitlePreferences.getApiKey(context, settings.provider)
    if (apiKey.isNullOrBlank()) return
    val config = AiClientConfig(
        provider = plan.provider,
        apiKey = apiKey,
        modelId = plan.modelId,
        baseUrl = AiSubtitlePreferences.baseUrlFor(settings),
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
    val cache = AiSubtitleCache(context)
    val titleHint = listOfNotNull(_uiState.value.contentName, _uiState.value.title.takeIf { it.isNotBlank() })
        .joinToString(" – ")

    AiSubtitleSession.job = scope.launch {
        val translated = withContext(Dispatchers.IO) { cache.load(plan.cacheKey) }
        var cues = plan.cues
        var published = false
        var lastPublishAt = 0L
        var dirty = false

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
            !published || _uiState.value.selectedAddonSubtitle?.url == syntheticUrl

        fun triggerCloudUpload() {
            val snapshotCues = cues
            val snapshotTranslated = translated.toMap()
            if (snapshotTranslated.isEmpty()) return
            val total = if (plan.isLiveEmbedded) plan.totalCues.coerceAtLeast(snapshotCues.size) else snapshotCues.size
            scope.launch {
                AiSubtitleCloudUploader.uploadIfEnabled(
                    context = context,
                    mediaId = contentId,
                    contentType = contentType,
                    season = currentSeason,
                    episode = currentEpisode,
                    targetLanguage = plan.target,
                    sourceKey = plan.cacheKey,
                    modelId = plan.modelId,
                    title = titleHint,
                    cues = snapshotCues,
                    translated = snapshotTranslated,
                    totalCount = total,
                )
            }
        }

        publishStatus(running = true)
        if (translated.isNotEmpty()) publish(force = true)

        var lastUploadedCount = 0
        var consecutiveErrors = 0
        while (isActive && stillSelected()) {
            if (plan.isLiveEmbedded) {
                val fresh = loadEmbeddedCues(plan.source.let { (it as AiSubtitleSource.Internal).track })
                if (fresh.size > cues.size) cues = (cues + fresh).distinctBy { it.key }.sortedBy { it.startMs }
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
                if (dirty) publish(force = true)
                if (translated.size > lastUploadedCount) {
                    lastUploadedCount = translated.size
                    triggerCloudUpload()
                }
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
                val lines = nextBatch!!.indices.map { cues[it].text }
                val context = nextBatch.contextIndices.map { cues[it].text }
                val result = aiClient.translate(
                    config,
                    AiTranslationRequest(lines, context, plan.target, plan.source.languageHint, titleHint)
                )
                nextBatch.indices.forEachIndexed { i, cueIndex ->
                    val text = result.getOrNull(i)?.trim().orEmpty()
                    translated[cues[cueIndex].key] = text.ifBlank { cues[cueIndex].text }
                }
                consecutiveErrors = 0
                withContext(Dispatchers.IO) {
                    runCatching { cache.save(plan.cacheKey, plan.target.code, plan.modelId, translated) }
                }
                if (!stillSelected()) break
                publish(force = false)
                publishStatus(running = true)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                consecutiveErrors++
                Log.w(AI_TAG, "AI translation batch failed: ${e.message}")
                publishStatus(running = consecutiveErrors < MAX_CONSECUTIVE_ERRORS, error = e.message)
                if (consecutiveErrors >= MAX_CONSECUTIVE_ERRORS) break
                delay(ERROR_BACKOFF_MS * consecutiveErrors)
            }
        }
        if (dirty && stillSelected()) publish(force = true)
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
        val srt = AiBatchPlanner.buildSrt(cues, translated) { AiRtlFormatter.format(it, targetCode) }
        val path = withContext(Dispatchers.IO) {
            val dir = File(context.cacheDir, "subtitles").also { it.mkdirs() }
            val file = File(dir, "ai_${synthetic.id}.srt")
            file.writeText(srt, Charsets.UTF_8)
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

    val srt = AiBatchPlanner.buildSrt(cues, translated)
    if (firstTime) {
        stopSidecarAddonSubtitle(clearView = true)
        _exoPlayer?.let { player ->
            player.trackSelectionParameters = player.trackSelectionParameters
                .buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                .build()
        }
        _uiState.update { it.copy(selectedAddonSubtitle = synthetic, selectedSubtitleTrackIndex = -1) }
        return startSidecarAddonSubtitle(synthetic, rawBodyLoader = { srt })
    }
    val parsed = withContext(Dispatchers.Default) { parseSidecarTimedCuesRobust(srt, synthetic.url).cues }
    if (parsed.isEmpty()) return false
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
