package com.nuvio.tv.ui.screens.player

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.tv.material3.Button
import androidx.tv.material3.ButtonDefaults
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.nuvio.tv.R
import com.nuvio.tv.core.player.ai.AiCostEstimator
import com.nuvio.tv.ui.components.NuvioDialog
import com.nuvio.tv.ui.theme.NuvioTheme
import kotlinx.coroutines.delay

/** Dialog flow: analyzing → cost confirmation (or an explanation why it can't run). */
@Composable
internal fun AiSubtitleTranslationDialog(
    source: AiSubtitleSource,
    isSelected: Boolean,
    analyze: suspend (AiSubtitleSource) -> AiAnalyzeResult,
    onConfirm: (AiTranslationPlan) -> Unit,
    onDisableSubtitles: () -> Unit,
    onDismiss: () -> Unit,
) {
    var result by remember(source) { mutableStateOf<AiAnalyzeResult?>(null) }
    LaunchedEffect(source) { result = analyze(source) }
    val primaryFocus = remember { FocusRequester() }
    val cancelFocus = remember { FocusRequester() }

    LaunchedEffect(result) {
        withFrameNanos { }
        if (result is AiAnalyzeResult.Ready) {
            runCatching { primaryFocus.requestFocus() }
        } else {
            runCatching { cancelFocus.requestFocus() }
        }
    }

    NuvioDialog(
        onDismiss = onDismiss,
        title = stringResource(R.string.ai_sub_dialog_title),
        width = 620.dp,
    ) {
        when (val r = result) {
            null -> InfoText(stringResource(R.string.ai_sub_analyzing))
            is AiAnalyzeResult.NotConfigured -> InfoText(stringResource(R.string.ai_sub_not_configured))
            is AiAnalyzeResult.BitmapUnsupported -> InfoText(stringResource(R.string.ai_sub_bitmap_unsupported))
            is AiAnalyzeResult.EmbeddedNeedsExoPlayer -> InfoText(stringResource(R.string.ai_sub_embedded_needs_exo))
            is AiAnalyzeResult.EmbeddedNotReady -> InfoText(stringResource(R.string.ai_sub_embedded_not_ready))
            is AiAnalyzeResult.Failed -> InfoText(stringResource(R.string.ai_sub_failed, r.message))
            is AiAnalyzeResult.Ready -> PlanDetails(r.plan)
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End,
        ) {
            if (isSelected) {
                Button(onClick = { onDisableSubtitles(); onDismiss() }, colors = secondaryColors()) {
                    Text(stringResource(R.string.ai_sub_disable_subtitles))
                }
                Spacer(Modifier.width(NuvioTheme.spacing.sm))
            }
            Button(
                onClick = onDismiss,
                colors = secondaryColors(),
                modifier = Modifier.focusRequester(cancelFocus),
            ) {
                Text(stringResource(R.string.action_cancel))
            }
            val ready = result as? AiAnalyzeResult.Ready
            if (ready != null) {
                Spacer(Modifier.width(NuvioTheme.spacing.sm))
                Button(
                    onClick = { onConfirm(ready.plan); onDismiss() },
                    modifier = Modifier.focusRequester(primaryFocus),
                ) {
                    Text(stringResource(R.string.ai_sub_translate_now))
                }
            }
        }
    }
}

@Composable
private fun secondaryColors() = ButtonDefaults.colors(
    containerColor = NuvioTheme.colors.BackgroundElevated,
    contentColor = NuvioTheme.colors.TextPrimary,
)

@Composable
private fun InfoText(text: String) {
    Text(text = text, style = MaterialTheme.typography.bodyMedium, color = NuvioTheme.colors.TextSecondary)
}

@Composable
private fun PlanDetails(plan: AiTranslationPlan) {
    val pending = (plan.totalCues - plan.cachedCues).coerceAtLeast(0)
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        DetailRow(stringResource(R.string.ai_sub_detail_language), "${plan.source.languageHint ?: "?"} → ${plan.target.nativeName}")
        DetailRow(stringResource(R.string.ai_sub_detail_model), "${plan.provider.displayName} · ${plan.modelId}")
        DetailRow(
            stringResource(R.string.ai_sub_detail_mode),
            stringResource(
                if (plan.mode == com.nuvio.tv.core.player.ai.AiTranslationMode.FULL) R.string.ai_sub_mode_full
                else R.string.ai_sub_mode_windowed
            )
        )
        DetailRow(
            stringResource(R.string.ai_sub_detail_lines),
            stringResource(R.string.ai_sub_lines_value, plan.totalCues, plan.cachedCues)
        )
        DetailRow(
            stringResource(R.string.ai_sub_detail_tokens),
            "~${plan.estimate.inputTokens + plan.estimate.outputTokens}"
        )
        val cost = if (pending == 0) {
            stringResource(R.string.ai_sub_cost_cached)
        } else {
            (if (plan.isApproximate) "~" else "") + AiCostEstimator.formatUsd(plan.estimate.costUsd)
        }
        DetailRow(stringResource(R.string.ai_sub_detail_cost), cost, highlight = true)
        if (plan.mode == com.nuvio.tv.core.player.ai.AiTranslationMode.WINDOWED && pending > 0) {
            InfoText(stringResource(R.string.ai_sub_windowed_note))
        }
        if (plan.isLiveEmbedded) InfoText(stringResource(R.string.ai_sub_embedded_note))
    }
}

@Composable
private fun DetailRow(label: String, value: String, highlight: Boolean = false) {
    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = NuvioTheme.colors.TextSecondary,
            modifier = Modifier.width(190.dp)
        )
        Text(
            text = value,
            style = if (highlight) MaterialTheme.typography.titleMedium else MaterialTheme.typography.bodyMedium,
            color = if (highlight) NuvioTheme.colors.Primary else NuvioTheme.colors.TextPrimary,
        )
    }
}

/** Small pill shown on the player while a translation is running or failed. */
@Composable
internal fun AiSubtitleStatusPill(modifier: Modifier = Modifier) {
    val status by AiSubtitleSession.status.collectAsStateWithLifecycle()
    val s = status ?: return
    var visible by remember(s.running, s.error) { mutableStateOf(true) }
    LaunchedEffect(s.running, s.error) {
        if (!s.running) { delay(5_000); visible = false }
    }
    if (!visible) return
    val text = when {
        s.error != null && !s.running -> stringResource(R.string.ai_sub_status_error, s.error)
        s.running -> stringResource(R.string.ai_sub_status_running, s.translated, s.total)
        else -> stringResource(R.string.ai_sub_status_done, s.translated)
    }
    Row(
        modifier = modifier
            .background(Color(0xCC111116), RoundedCornerShape(16.dp))
            .padding(horizontal = 14.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        androidx.compose.foundation.layout.Box(
            Modifier.size(8.dp).background(
                if (s.error != null) Color(0xFFFF6B6B) else NuvioTheme.colors.Primary,
                RoundedCornerShape(4.dp)
            )
        )
        Spacer(Modifier.width(8.dp))
        Text(text = text, style = MaterialTheme.typography.labelMedium, color = Color.White, maxLines = 1)
    }
}
