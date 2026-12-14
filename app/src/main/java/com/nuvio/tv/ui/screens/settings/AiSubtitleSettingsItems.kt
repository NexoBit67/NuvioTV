package com.nuvio.tv.ui.screens.settings

import android.graphics.Bitmap
import android.view.KeyEvent
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.tv.material3.Border
import androidx.tv.material3.Button
import androidx.tv.material3.ButtonDefaults
import androidx.tv.material3.Card
import androidx.tv.material3.CardDefaults
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.nuvio.tv.R
import com.nuvio.tv.core.player.ai.AiClientConfig
import com.nuvio.tv.core.player.ai.AiProvider
import com.nuvio.tv.core.player.ai.AiSubtitleEncryptedVault
import com.nuvio.tv.core.player.ai.AiSubtitleModels
import com.nuvio.tv.core.player.ai.AiSubtitlePreferences
import com.nuvio.tv.core.player.ai.AiTranslationClient
import com.nuvio.tv.core.player.ai.AiTranslationMode
import com.nuvio.tv.core.player.ai.JevRecommendationService
import com.nuvio.tv.core.qr.QrCodeGenerator
import com.nuvio.tv.core.server.AiConfigQrServer
import com.nuvio.tv.core.server.DeviceIpAddress
import com.nuvio.tv.ui.components.NuvioDialog
import com.nuvio.tv.ui.screens.addon.QrCodeOverlay
import com.nuvio.tv.ui.screens.player.clearAiSubtitleCache
import com.nuvio.tv.ui.theme.NuvioTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private enum class AiSettingsDialog {
    PROVIDER,
    API_KEY,
    QR_PAIR,
    CUSTOM_BASE_URL,
    MODEL,
    CUSTOM_MODEL,
    EDIT_PRICE,
    TARGET_LANGUAGE,
    MODE,
    VAULT_SAVE,
    VAULT_RESTORE,
    JEV_API_KEY,
}

/**
 * Self-contained AI subtitle translation settings rows hooked into PlaybackSubtitlesSection.
 * Keeps AI settings device-local and outside PlayerSettingsDataStore.
 */
@Composable
internal fun aiSubtitleSettingsItems(enabled: Boolean) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    AiSubtitlePreferences.ensureLoaded(context)
    val settings by AiSubtitlePreferences.settings.collectAsStateWithLifecycle()

    var activeDialog by remember { mutableStateOf<AiSettingsDialog?>(null) }
    var modelsExpanded by remember { mutableStateOf(false) }
    var testingConnection by remember { mutableStateOf(false) }
    var refreshingModels by remember { mutableStateOf(false) }
    var vaultBusy by remember { mutableStateOf(false) }

    SettingsSectionLabel(text = stringResource(R.string.ai_sub_settings_section))

    SettingsToggleRow(
        title = stringResource(R.string.ai_sub_enable_title),
        subtitle = stringResource(R.string.ai_sub_enable_desc),
        checked = settings.enabled,
        onToggle = { AiSubtitlePreferences.setEnabled(context, !settings.enabled) },
        enabled = enabled,
    )

    if (settings.enabled) {
        val maskedKey = remember(settings.provider, settings.providersWithKey) {
            if (settings.hasKeyForProvider) {
                AiSubtitlePreferences.maskKey(AiSubtitlePreferences.getApiKey(context, settings.provider))
            } else {
                ""
            }
        }
        val targetLangLabel = if (settings.targetLanguage == AiSubtitleModels.AUTO_LANGUAGE) {
            stringResource(R.string.ai_sub_target_auto)
        } else {
            AiSubtitleModels.targetLanguages.firstOrNull { it.code == settings.targetLanguage }
                ?.let { "${it.nativeName} (${it.englishName})" }
                ?: settings.targetLanguage
        }
        val modeLabel = stringResource(
            if (settings.mode == AiTranslationMode.FULL) R.string.ai_sub_mode_full
            else R.string.ai_sub_mode_windowed
        )

        SettingsActionRow(
            title = stringResource(R.string.ai_sub_provider_title),
            subtitle = stringResource(R.string.ai_sub_provider_desc),
            value = settings.provider.displayName,
            onClick = { activeDialog = AiSettingsDialog.PROVIDER },
            enabled = enabled,
        )

        SettingsActionRow(
            title = stringResource(R.string.ai_sub_qr_title),
            subtitle = stringResource(R.string.ai_sub_qr_desc),
            onClick = { activeDialog = AiSettingsDialog.QR_PAIR },
            enabled = enabled,
        )

        SettingsActionRow(
            title = stringResource(R.string.ai_sub_apikey_title),
            subtitle = stringResource(R.string.ai_sub_apikey_desc),
            value = maskedKey.ifBlank { stringResource(R.string.ai_sub_not_set) },
            onClick = { activeDialog = AiSettingsDialog.API_KEY },
            enabled = enabled,
        )

        if (settings.provider == AiProvider.CUSTOM) {
            SettingsActionRow(
                title = stringResource(R.string.ai_sub_base_url_title),
                subtitle = stringResource(R.string.ai_sub_base_url_desc),
                value = settings.customBaseUrl.ifBlank { stringResource(R.string.ai_sub_not_set) },
                onClick = { activeDialog = AiSettingsDialog.CUSTOM_BASE_URL },
                enabled = enabled,
            )
        }

        val effectiveModels = settings.liveModels.ifEmpty { AiSubtitleModels.presetsFor(settings.provider) }
        val isFav = settings.favoriteModels.any { it.equals(settings.modelId, ignoreCase = true) }
        val preset = effectiveModels.firstOrNull { it.id.equals(settings.modelId, ignoreCase = true) }
            ?: AiSubtitleModels.findPreset(settings.provider, settings.modelId)
        val modelName = preset?.label ?: settings.modelId.ifBlank { stringResource(R.string.ai_sub_not_set) }
        val modelDisplay = if (isFav && settings.modelId.isNotBlank()) "★ $modelName" else modelName
        val (activeInPrice, activeOutPrice) = AiSubtitleModels.pricingFor(settings.provider, settings.modelId)
        SettingsActionRow(
            title = stringResource(R.string.ai_sub_model_title),
            subtitle = stringResource(R.string.ai_sub_model_desc),
            value = modelDisplay,
            onClick = {
                modelsExpanded = false
                activeDialog = if (effectiveModels.isEmpty() && settings.favoriteModels.isEmpty()) {
                    AiSettingsDialog.CUSTOM_MODEL
                } else {
                    AiSettingsDialog.MODEL
                }
            },
            enabled = enabled,
        )

        if (settings.modelId.isNotBlank()) {
            SettingsToggleRow(
                title = stringResource(R.string.ai_sub_favorite_model_title),
                subtitle = stringResource(R.string.ai_sub_favorite_model_desc),
                checked = isFav,
                onToggle = { AiSubtitlePreferences.toggleFavoriteModel(context, settings.modelId) },
                enabled = enabled,
            )

            SettingsActionRow(
                title = stringResource(R.string.ai_sub_edit_price_title),
                subtitle = stringResource(R.string.ai_sub_edit_price_desc),
                value = "\$${activeInPrice} / \$${activeOutPrice}",
                onClick = { activeDialog = AiSettingsDialog.EDIT_PRICE },
                enabled = enabled,
            )
        }

        val refreshMissingMsg = stringResource(R.string.ai_sub_not_configured)
        val refreshOkFmt = stringResource(R.string.ai_sub_refresh_models_success)
        val refreshFailFmt = stringResource(R.string.ai_sub_refresh_models_failed)
        SettingsActionRow(
            title = stringResource(R.string.ai_sub_refresh_models_title),
            subtitle = stringResource(R.string.ai_sub_refresh_models_desc),
            value = when {
                refreshingModels -> stringResource(R.string.ai_sub_refreshing_models)
                settings.liveModels.isNotEmpty() -> "Live (${settings.liveModels.size})"
                else -> null
            },
            onClick = {
                if (refreshingModels) return@SettingsActionRow
                val key = AiSubtitlePreferences.getApiKey(context, settings.provider)
                val baseUrl = AiSubtitlePreferences.baseUrlFor(settings)
                if (key.isNullOrBlank() || baseUrl.isBlank()) {
                    Toast.makeText(context, refreshMissingMsg, Toast.LENGTH_LONG).show()
                    return@SettingsActionRow
                }
                refreshingModels = true
                scope.launch {
                    val res = AiTranslationClient().fetchLatestModels(
                        AiClientConfig(settings.provider, key, settings.modelId, baseUrl),
                        limit = 40
                    )
                    refreshingModels = false
                    res.fold(
                        onSuccess = { models ->
                            AiSubtitlePreferences.setLiveModels(context, settings.provider, models)
                            Toast.makeText(context, String.format(refreshOkFmt, models.size), Toast.LENGTH_SHORT).show()
                        },
                        onFailure = { err ->
                            Toast.makeText(context, String.format(refreshFailFmt, err.message ?: ""), Toast.LENGTH_LONG).show()
                        }
                    )
                }
            },
            enabled = enabled && !refreshingModels,
        )

        SettingsActionRow(
            title = stringResource(R.string.ai_sub_target_lang_title),
            subtitle = stringResource(R.string.ai_sub_target_lang_desc),
            value = targetLangLabel,
            onClick = { activeDialog = AiSettingsDialog.TARGET_LANGUAGE },
            enabled = enabled,
        )

        SettingsActionRow(
            title = stringResource(R.string.ai_sub_mode_title),
            subtitle = stringResource(R.string.ai_sub_mode_desc),
            value = modeLabel,
            onClick = { activeDialog = AiSettingsDialog.MODE },
            enabled = enabled,
        )

        SettingsToggleRow(
            title = stringResource(R.string.ai_sub_cloud_upload_title),
            subtitle = stringResource(R.string.ai_sub_cloud_upload_desc),
            checked = settings.cloudUploadEnabled,
            onToggle = { AiSubtitlePreferences.setCloudUploadEnabled(context, !settings.cloudUploadEnabled) },
            enabled = enabled,
        )

        SettingsActionRow(
            title = stringResource(R.string.ai_sub_vault_save_title),
            subtitle = stringResource(R.string.ai_sub_vault_save_desc),
            value = if (vaultBusy) stringResource(R.string.ai_sub_vault_busy) else null,
            onClick = { activeDialog = AiSettingsDialog.VAULT_SAVE },
            enabled = enabled && !vaultBusy,
        )

        SettingsActionRow(
            title = stringResource(R.string.ai_sub_vault_restore_title),
            subtitle = stringResource(R.string.ai_sub_vault_restore_desc),
            value = if (vaultBusy) stringResource(R.string.ai_sub_vault_busy) else null,
            onClick = { activeDialog = AiSettingsDialog.VAULT_RESTORE },
            enabled = enabled && !vaultBusy,
        )

        val testOkFmt = stringResource(R.string.ai_sub_test_success)
        val testFailFmt = stringResource(R.string.ai_sub_test_failed)
        val testMissingMsg = stringResource(R.string.ai_sub_not_configured)
        SettingsActionRow(
            title = stringResource(R.string.ai_sub_test_title),
            subtitle = stringResource(R.string.ai_sub_test_desc),
            value = if (testingConnection) stringResource(R.string.ai_sub_testing) else null,
            onClick = {
                if (testingConnection) return@SettingsActionRow
                val key = AiSubtitlePreferences.getApiKey(context, settings.provider)
                val baseUrl = AiSubtitlePreferences.baseUrlFor(settings)
                if (key.isNullOrBlank() || settings.modelId.isBlank() || baseUrl.isBlank()) {
                    Toast.makeText(context, testMissingMsg, Toast.LENGTH_LONG).show()
                    return@SettingsActionRow
                }
                testingConnection = true
                scope.launch {
                    val result = AiTranslationClient().testConnection(
                        AiClientConfig(settings.provider, key, settings.modelId, baseUrl)
                    )
                    testingConnection = false
                    val msg = result.fold(
                        onSuccess = { String.format(testOkFmt, settings.provider.displayName) },
                        onFailure = { String.format(testFailFmt, it.message ?: it.javaClass.simpleName) }
                    )
                    Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                }
            },
            enabled = enabled && !testingConnection,
        )

        val cacheClearedFmt = stringResource(R.string.ai_sub_cache_cleared)
        SettingsActionRow(
            title = stringResource(R.string.ai_sub_clear_cache_title),
            subtitle = stringResource(R.string.ai_sub_clear_cache_desc),
            onClick = {
                scope.launch {
                    val count = withContext(Dispatchers.IO) { clearAiSubtitleCache(context) }
                    Toast.makeText(context, String.format(cacheClearedFmt, count), Toast.LENGTH_SHORT).show()
                }
            },
            enabled = enabled,
        )
    }

    var testingJev by remember { mutableStateOf(false) }
    SettingsToggleRow(
        title = "AI For You Picks (TypeSafe Jev)",
        subtitle = "Automatically rank movies & shows inside every Collection folder for your personal taste.",
        checked = settings.jevRecommendationsEnabled,
        onToggle = { AiSubtitlePreferences.setJevRecommendationsEnabled(context, !settings.jevRecommendationsEnabled) },
        enabled = enabled,
    )

    SettingsActionRow(
        title = "TypeSafe Jev API Key",
        subtitle = "Saved locally and synced encrypted via your AI Vault.",
        value = if (settings.hasJevKey) AiSubtitlePreferences.maskKey(AiSubtitlePreferences.getJevApiKey(context)) else "Not set",
        onClick = { activeDialog = AiSettingsDialog.JEV_API_KEY },
        enabled = enabled,
    )

    if (settings.hasJevKey) {
        SettingsActionRow(
            title = "Test TypeSafe Jev Connection",
            subtitle = "Verify your TypeSafe Jev API key (~150-300ms).",
            value = if (testingJev) "Testing…" else null,
            onClick = {
                if (testingJev) return@SettingsActionRow
                val key = AiSubtitlePreferences.getJevApiKey(context).orEmpty()
                testingJev = true
                scope.launch {
                    val res = JevRecommendationService.testConnection(key)
                    testingJev = false
                    val msg = res.fold(
                        onSuccess = { (ms, _) -> "Jev OK (${ms}ms)" },
                        onFailure = { "Jev failed: ${it.message}" }
                    )
                    Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                }
            },
            enabled = enabled && !testingJev,
        )
    }

    when (activeDialog) {
        AiSettingsDialog.PROVIDER -> {
            AiChoiceDialog(
                title = stringResource(R.string.ai_sub_provider_title),
                options = AiProvider.entries.map { it.id to it.displayName },
                selectedId = settings.provider.id,
                onSelected = { id ->
                    AiSubtitlePreferences.setProvider(context, AiProvider.fromId(id))
                    activeDialog = null
                },
                onDismiss = { activeDialog = null },
            )
        }
        AiSettingsDialog.API_KEY -> {
            AiTextInputDialog(
                title = stringResource(R.string.ai_sub_apikey_title),
                subtitle = stringResource(R.string.ai_sub_apikey_dialog_subtitle, settings.provider.displayName),
                placeholder = stringResource(R.string.ai_sub_apikey_placeholder),
                initialValue = AiSubtitlePreferences.getApiKey(context, settings.provider).orEmpty(),
                onSave = { value ->
                    AiSubtitlePreferences.setApiKey(context, settings.provider, value)
                    activeDialog = null
                },
                onClear = {
                    AiSubtitlePreferences.setApiKey(context, settings.provider, null)
                    activeDialog = null
                },
                onDismiss = { activeDialog = null },
            )
        }
        AiSettingsDialog.CUSTOM_BASE_URL -> {
            AiTextInputDialog(
                title = stringResource(R.string.ai_sub_base_url_title),
                subtitle = stringResource(R.string.ai_sub_base_url_desc),
                placeholder = "https://api.example.com/v1",
                initialValue = settings.customBaseUrl,
                onSave = { value ->
                    AiSubtitlePreferences.setCustomBaseUrl(context, value)
                    activeDialog = null
                },
                onClear = {
                    AiSubtitlePreferences.setCustomBaseUrl(context, "")
                    activeDialog = null
                },
                onDismiss = { activeDialog = null },
            )
        }
        AiSettingsDialog.MODEL -> {
            val customLabel = stringResource(R.string.ai_sub_model_custom)
            val seeMoreFmt = stringResource(R.string.ai_sub_see_more_models)
            val mergedModels = buildList {
                val seen = HashSet<String>()
                for (m in settings.liveModels + AiSubtitleModels.presetsFor(settings.provider)) {
                    if (seen.add(m.id.lowercase())) add(m)
                }
            }
            val favLower = settings.favoriteModels.map { it.lowercase() }.toSet()
            val favOptions = settings.favoriteModels.map { favId ->
                val known = mergedModels.firstOrNull { it.id.equals(favId, ignoreCase = true) }
                val customOverride = settings.customPrices[AiSubtitlePreferences.priceKey(settings.provider, favId)]
                val (inP, outP) = customOverride
                    ?: known?.let { it.inputPerMillion to it.outputPerMillion }
                    ?: AiSubtitleModels.pricingFor(settings.provider, favId)
                favId to "★ ${known?.label ?: favId} (\$${inP} / \$${outP} per 1M)"
            }
            val nonFav = mergedModels.filterNot { it.id.lowercase() in favLower }
            val visible = if (modelsExpanded) nonFav else nonFav.take(4)
            val hiddenCount = (nonFav.size - visible.size).coerceAtLeast(0)
            val modelOptions = visible.map { m ->
                val customOverride = settings.customPrices[AiSubtitlePreferences.priceKey(settings.provider, m.id)]
                val inP = customOverride?.first ?: m.inputPerMillion
                val outP = customOverride?.second ?: m.outputPerMillion
                m.id to "${m.label} (\$${inP} / \$${outP} per 1M)"
            }
            val allListed = (favOptions + modelOptions).map { it.first.lowercase() }.toSet()
            val options = buildList {
                addAll(favOptions)
                addAll(modelOptions)
                if (hiddenCount > 0) {
                    add("__see_more__" to String.format(seeMoreFmt, hiddenCount))
                }
                add("__custom__" to customLabel)
            }
            AiChoiceDialog(
                title = stringResource(R.string.ai_sub_model_title),
                options = options,
                selectedId = if (settings.modelId.lowercase() in allListed) settings.modelId else "__custom__",
                onSelected = { id ->
                    when (id) {
                        "__see_more__" -> modelsExpanded = true
                        "__custom__" -> activeDialog = AiSettingsDialog.CUSTOM_MODEL
                        else -> {
                            AiSubtitlePreferences.setModel(context, id)
                            activeDialog = null
                        }
                    }
                },
                onDismiss = { activeDialog = null },
            )
        }
        AiSettingsDialog.EDIT_PRICE -> {
            val (curIn, curOut) = AiSubtitleModels.pricingFor(settings.provider, settings.modelId)
            val invalidMsg = stringResource(R.string.ai_sub_edit_price_invalid)
            AiTextInputDialog(
                title = stringResource(R.string.ai_sub_edit_price_title),
                subtitle = "${settings.modelId} — ${stringResource(R.string.ai_sub_edit_price_hint)}",
                placeholder = "0.25 / 2.00",
                initialValue = "$curIn / $curOut",
                onSave = { raw ->
                    val nums = raw.replace("$", "").split(Regex("[/,\\s]+"))
                        .mapNotNull { it.trim().toDoubleOrNull() }
                        .filter { it >= 0.0 }
                    if (nums.size >= 2) {
                        AiSubtitlePreferences.setCustomPrice(context, settings.provider, settings.modelId, nums[0], nums[1])
                        activeDialog = null
                    } else {
                        Toast.makeText(context, invalidMsg, Toast.LENGTH_SHORT).show()
                    }
                },
                onClear = {
                    AiSubtitlePreferences.clearCustomPrice(context, settings.provider, settings.modelId)
                    activeDialog = null
                },
                onDismiss = { activeDialog = null },
            )
        }
        AiSettingsDialog.VAULT_SAVE -> {
            val savedFmt = stringResource(R.string.ai_sub_vault_saved)
            val failedFmt = stringResource(R.string.ai_sub_vault_failed)
            AiTextInputDialog(
                title = stringResource(R.string.ai_sub_vault_save_title),
                subtitle = stringResource(R.string.ai_sub_vault_pin_hint),
                placeholder = "PIN / Passphrase",
                initialValue = "",
                onSave = { pin ->
                    activeDialog = null
                    vaultBusy = true
                    scope.launch {
                        val res = AiSubtitleEncryptedVault.uploadVault(context, pin)
                        vaultBusy = false
                        val msg = res.fold(
                            onSuccess = { String.format(savedFmt, it) },
                            onFailure = { String.format(failedFmt, it.message ?: "") }
                        )
                        Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                    }
                },
                onClear = null,
                onDismiss = { activeDialog = null },
            )
        }
        AiSettingsDialog.VAULT_RESTORE -> {
            val restoredFmt = stringResource(R.string.ai_sub_vault_restored)
            val failedFmt = stringResource(R.string.ai_sub_vault_failed)
            AiTextInputDialog(
                title = stringResource(R.string.ai_sub_vault_restore_title),
                subtitle = stringResource(R.string.ai_sub_vault_pin_hint),
                placeholder = "PIN / Passphrase",
                initialValue = "",
                onSave = { pin ->
                    activeDialog = null
                    vaultBusy = true
                    scope.launch {
                        val res = AiSubtitleEncryptedVault.restoreVault(context, pin)
                        vaultBusy = false
                        val msg = res.fold(
                            onSuccess = { String.format(restoredFmt, it) },
                            onFailure = { String.format(failedFmt, it.message ?: "") }
                        )
                        Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                    }
                },
                onClear = null,
                onDismiss = { activeDialog = null },
            )
        }
        AiSettingsDialog.JEV_API_KEY -> {
            AiTextInputDialog(
                title = "TypeSafe Jev API Key",
                subtitle = "Enter your TypeSafe API key for instant For You picks inside Collections.",
                placeholder = "ts_...",
                initialValue = AiSubtitlePreferences.getJevApiKey(context).orEmpty(),
                onSave = { value ->
                    AiSubtitlePreferences.setJevApiKey(context, value)
                    JevRecommendationService.clearCache()
                    activeDialog = null
                },
                onClear = {
                    AiSubtitlePreferences.setJevApiKey(context, null)
                    JevRecommendationService.clearCache()
                    activeDialog = null
                },
                onDismiss = { activeDialog = null },
            )
        }
        AiSettingsDialog.CUSTOM_MODEL -> {
            AiTextInputDialog(
                title = stringResource(R.string.ai_sub_model_custom),
                subtitle = stringResource(R.string.ai_sub_model_desc),
                placeholder = "e.g. gpt-4o-mini",
                initialValue = settings.modelId,
                onSave = { value ->
                    if (value.isNotBlank()) AiSubtitlePreferences.setModel(context, value)
                    activeDialog = null
                },
                onClear = null,
                onDismiss = { activeDialog = null },
            )
        }
        AiSettingsDialog.TARGET_LANGUAGE -> {
            val autoLabel = stringResource(R.string.ai_sub_target_auto)
            val options = listOf(AiSubtitleModels.AUTO_LANGUAGE to autoLabel) +
                AiSubtitleModels.targetLanguages.map { it.code to "${it.nativeName} – ${it.englishName}" }
            AiChoiceDialog(
                title = stringResource(R.string.ai_sub_target_lang_title),
                options = options,
                selectedId = settings.targetLanguage,
                onSelected = { code ->
                    AiSubtitlePreferences.setTargetLanguage(context, code)
                    activeDialog = null
                },
                onDismiss = { activeDialog = null },
            )
        }
        AiSettingsDialog.MODE -> {
            val options = listOf(
                AiTranslationMode.FULL.id to stringResource(R.string.ai_sub_mode_full),
                AiTranslationMode.WINDOWED.id to stringResource(R.string.ai_sub_mode_windowed),
            )
            AiChoiceDialog(
                title = stringResource(R.string.ai_sub_mode_title),
                options = options,
                selectedId = settings.mode.id,
                onSelected = { id ->
                    AiSubtitlePreferences.setMode(context, AiTranslationMode.fromId(id))
                    activeDialog = null
                },
                onDismiss = { activeDialog = null },
            )
        }
        AiSettingsDialog.QR_PAIR -> {
            AiQrPairDialog(
                onPaired = { activeDialog = null },
                onDismiss = { activeDialog = null },
            )
        }
        null -> Unit
    }
}

@Composable
private fun AiChoiceDialog(
    title: String,
    options: List<Pair<String, String>>,
    selectedId: String,
    onSelected: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    NuvioDialog(onDismiss = onDismiss, title = title, width = 560.dp) {
        LazyColumn(
            modifier = Modifier.fillMaxWidth().heightIn(max = 360.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            items(options, key = { it.first }) { (id, label) ->
                val selected = id == selectedId
                Card(
                    onClick = { onSelected(id) },
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.colors(
                        containerColor = if (selected) NuvioTheme.colors.Primary.copy(alpha = 0.22f)
                        else NuvioTheme.colors.BackgroundElevated,
                        focusedContainerColor = NuvioTheme.colors.FocusBackground,
                    ),
                    shape = CardDefaults.shape(RoundedCornerShape(10.dp)),
                    scale = CardDefaults.scale(focusedScale = 1f),
                ) {
                    Text(
                        text = if (selected) "✓  $label" else label,
                        style = MaterialTheme.typography.bodyMedium,
                        color = NuvioTheme.colors.TextPrimary,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun AiTextInputDialog(
    title: String,
    subtitle: String,
    placeholder: String,
    initialValue: String,
    onSave: (String) -> Unit,
    onClear: (() -> Unit)?,
    onDismiss: () -> Unit,
) {
    var value by remember(initialValue) { mutableStateOf(initialValue) }
    var isInputFocused by remember { mutableStateOf(false) }
    val inputFocusRequester = remember { FocusRequester() }
    val keyboardController = LocalSoftwareKeyboardController.current

    NuvioDialog(onDismiss = onDismiss, title = title, subtitle = subtitle, width = 660.dp) {
        Card(
            onClick = { inputFocusRequester.requestFocus() },
            modifier = Modifier
                .fillMaxWidth()
                .onFocusChanged { isInputFocused = it.isFocused || it.hasFocus },
            colors = CardDefaults.colors(
                containerColor = NuvioTheme.colors.BackgroundElevated,
                focusedContainerColor = NuvioTheme.colors.BackgroundElevated,
            ),
            border = CardDefaults.border(
                border = Border(
                    border = BorderStroke(NuvioTheme.spacing.hairline, NuvioTheme.colors.Border),
                    shape = RoundedCornerShape(10.dp),
                ),
                focusedBorder = Border(
                    border = NuvioTheme.focusRing.border(NuvioTheme.spacing.xxs),
                    shape = RoundedCornerShape(10.dp),
                ),
            ),
            shape = CardDefaults.shape(RoundedCornerShape(10.dp)),
            scale = CardDefaults.scale(focusedScale = 1f),
        ) {
            Box(modifier = Modifier.padding(horizontal = 14.dp, vertical = NuvioTheme.spacing.md)) {
                BasicTextField(
                    value = value,
                    onValueChange = { value = it },
                    modifier = Modifier
                        .fillMaxWidth()
                        .focusRequester(inputFocusRequester)
                        .onKeyEvent { event ->
                            event.nativeKeyEvent.keyCode == KeyEvent.KEYCODE_DPAD_CENTER &&
                                event.nativeKeyEvent.action == KeyEvent.ACTION_DOWN
                        },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { keyboardController?.hide() }),
                    textStyle = MaterialTheme.typography.bodyMedium.copy(
                        color = NuvioTheme.colors.TextPrimary,
                        textDirection = TextDirection.Content,
                    ),
                    cursorBrush = SolidColor(if (isInputFocused) NuvioTheme.colors.Primary else Color.Transparent),
                    decorationBox = { inner ->
                        if (value.isBlank()) {
                            Text(
                                text = placeholder,
                                style = MaterialTheme.typography.bodyMedium,
                                color = NuvioTheme.colors.TextTertiary,
                            )
                        }
                        inner()
                    },
                )
            }
        }

        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            Button(
                onClick = onDismiss,
                colors = ButtonDefaults.colors(
                    containerColor = NuvioTheme.colors.BackgroundElevated,
                    contentColor = NuvioTheme.colors.TextPrimary,
                ),
            ) { Text(stringResource(R.string.action_cancel)) }
            if (onClear != null) {
                Spacer(Modifier.width(NuvioTheme.spacing.sm))
                Button(
                    onClick = onClear,
                    colors = ButtonDefaults.colors(
                        containerColor = NuvioTheme.colors.BackgroundElevated,
                        contentColor = NuvioTheme.colors.TextPrimary,
                    ),
                ) { Text(stringResource(R.string.ai_sub_clear)) }
            }
            Spacer(Modifier.width(NuvioTheme.spacing.sm))
            Button(onClick = { onSave(value.trim()) }) {
                Text(stringResource(R.string.action_save))
            }
        }
    }
}

@Composable
private fun AiQrPairDialog(
    onPaired: () -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var server by remember { mutableStateOf<AiConfigQrServer?>(null) }
    var serverUrl by remember { mutableStateOf<String?>(null) }
    var qrBitmap by remember { mutableStateOf<Bitmap?>(null) }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    val savedToast = stringResource(R.string.ai_sub_qr_saved)
    val noIpMsg = stringResource(R.string.ai_sub_qr_no_network)

    LaunchedEffect(Unit) {
        val ip = withContext(Dispatchers.IO) { DeviceIpAddress.get(context) }
        if (ip.isNullOrBlank()) {
            errorMessage = noIpMsg
            return@LaunchedEffect
        }
        val started = withContext(Dispatchers.IO) {
            AiConfigQrServer.startOnAvailablePort(
                onSubmitted = { cfg ->
                    AiSubtitlePreferences.applyRemoteConfig(
                        context = context,
                        provider = cfg.provider,
                        apiKey = cfg.apiKey,
                        modelId = cfg.modelId,
                        customBaseUrl = cfg.customBaseUrl,
                        mode = cfg.mode,
                        targetLanguage = cfg.targetLanguage,
                    )
                    scope.launch(Dispatchers.Main) {
                        Toast.makeText(context, savedToast, Toast.LENGTH_LONG).show()
                        onPaired()
                    }
                }
            )
        }
        if (started == null) {
            errorMessage = noIpMsg
            return@LaunchedEffect
        }
        val url = "http://$ip:${started.listeningPort}/pair/${started.token}"
        val bitmap = withContext(Dispatchers.Default) { QrCodeGenerator.generate(url, size = 360) }
        server = started
        serverUrl = url
        qrBitmap = bitmap
    }

    DisposableEffect(Unit) {
        onDispose { runCatching { server?.stop() } }
    }

    if (errorMessage != null) {
        NuvioDialog(onDismiss = onDismiss, title = stringResource(R.string.ai_sub_qr_title), width = 520.dp) {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    text = errorMessage.orEmpty(),
                    style = MaterialTheme.typography.bodyMedium,
                    color = NuvioTheme.colors.TextSecondary,
                )
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    Button(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) }
                }
            }
        }
    } else {
        Dialog(
            onDismissRequest = onDismiss,
            properties = DialogProperties(usePlatformDefaultWidth = false),
        ) {
            QrCodeOverlay(
                qrBitmap = qrBitmap,
                serverUrl = serverUrl,
                instruction = stringResource(R.string.ai_sub_qr_instruction),
                onClose = onDismiss,
                qrSize = 200.dp,
            )
        }
    }
}
