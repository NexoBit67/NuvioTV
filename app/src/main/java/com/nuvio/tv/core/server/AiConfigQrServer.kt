package com.nuvio.tv.core.server

import com.nuvio.tv.core.player.ai.AiProvider
import com.nuvio.tv.core.player.ai.AiSubtitleModels
import com.nuvio.tv.core.player.ai.AiTranslationMode
import fi.iki.elonen.NanoHTTPD
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/** Values submitted from the phone setup page. */
data class AiRemoteConfig(
    val provider: AiProvider,
    val apiKey: String?,
    val modelId: String?,
    val customBaseUrl: String?,
    val mode: AiTranslationMode?,
    val targetLanguage: String?,
)

/**
 * Short-lived LAN server that lets a phone submit the AI API key (typing keys with a remote is painful).
 * Only `/pair/<token>` with a random 128-bit token is served; it expires after [ttlMs] or one submission.
 */
class AiConfigQrServer private constructor(
    port: Int,
    val token: String,
    private val ttlMs: Long,
    private val onSubmitted: (AiRemoteConfig) -> Unit,
) : NanoHTTPD(port) {
    private val createdAt = System.currentTimeMillis()
    private val consumedFlag = AtomicBoolean(false)
    val consumed: Boolean get() = consumedFlag.get()

    private fun expired() = consumedFlag.get() || System.currentTimeMillis() - createdAt > ttlMs

    override fun serve(session: IHTTPSession): Response {
        val path = "/pair/$token"
        if (session.uri != path || expired()) {
            return newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "Not found")
        }
        return when (session.method) {
            Method.GET -> html(Response.Status.OK, AiConfigWebPage.form(path))
            Method.POST -> handleSubmit(session)
            else -> newFixedLengthResponse(Response.Status.METHOD_NOT_ALLOWED, MIME_PLAINTEXT, "")
        }
    }

    private fun handleSubmit(session: IHTTPSession): Response {
        val length = session.headers["content-length"]?.toLongOrNull() ?: 0L
        if (length <= 0 || length > MAX_BODY) return html(Response.Status.BAD_REQUEST, AiConfigWebPage.result(false))
        val files = HashMap<String, String>()
        runCatching { session.parseBody(files) }
            .onFailure { return html(Response.Status.BAD_REQUEST, AiConfigWebPage.result(false)) }
        val params = session.parameters.mapValues { it.value.firstOrNull().orEmpty().trim() }
        val provider = AiProvider.fromId(params["provider"])
        val apiKey = params["apiKey"]?.takeIf { it.isNotBlank() }
        if (apiKey == null) return html(Response.Status.BAD_REQUEST, AiConfigWebPage.result(false))
        val config = AiRemoteConfig(
            provider = provider,
            apiKey = apiKey,
            modelId = params["customModel"]?.takeIf { it.isNotBlank() } ?: params["model"]?.takeIf { it.isNotBlank() },
            customBaseUrl = params["baseUrl"]?.takeIf {
                it.startsWith("http://", ignoreCase = true) || it.startsWith("https://", ignoreCase = true)
            },
            mode = params["mode"]?.let { AiTranslationMode.fromId(it) },
            targetLanguage = params["target"]?.takeIf { it.isNotBlank() },
        )
        if (!consumedFlag.compareAndSet(false, true)) {
            return newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "Not found")
        }
        onSubmitted(config)
        return html(Response.Status.OK, AiConfigWebPage.result(true))
    }

    private fun html(status: Response.Status, body: String) =
        newFixedLengthResponse(status, "text/html; charset=utf-8", body)

    companion object {
        private const val MAX_BODY = 16 * 1024L
        const val DEFAULT_TTL_MS = 5 * 60_000L

        fun newToken(): String {
            val bytes = ByteArray(16)
            SecureRandom().nextBytes(bytes)
            return bytes.joinToString("") { String.format(Locale.US, "%02x", it) }
        }

        fun startOnAvailablePort(
            onSubmitted: (AiRemoteConfig) -> Unit,
            startPort: Int = 8110,
            maxAttempts: Int = 10,
            ttlMs: Long = DEFAULT_TTL_MS,
        ): AiConfigQrServer? {
            val token = newToken()
            for (port in startPort until startPort + maxAttempts) {
                val server = AiConfigQrServer(port, token, ttlMs, onSubmitted)
                val started = runCatching { server.start(SOCKET_READ_TIMEOUT, true) }
                if (started.isSuccess) return server
                runCatching { server.stop() }
            }
            return null
        }
    }
}

internal object AiConfigWebPage {
    private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

    fun form(action: String): String {
        val providers = AiProvider.entries.joinToString("") { "<option value=\"${it.id}\">${esc(it.displayName)}</option>" }
        val modelsJs = AiProvider.entries.joinToString(",") { p ->
            "\"${p.id}\":[" + AiSubtitleModels.presetsFor(p).joinToString(",") {
                "[\"${it.id}\",\"${esc(it.label)} (\$${it.inputPerMillion} / \$${it.outputPerMillion} per 1M)\"]"
            } + "]"
        }
        val langs = "<option value=\"auto\">Auto (preferred subtitle language)</option>" +
            AiSubtitleModels.targetLanguages.joinToString("") {
                "<option value=\"${it.code}\">${esc(it.nativeName)} – ${esc(it.englishName)}</option>"
            }
        return """<!doctype html><html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>Nuvio – AI Subtitles</title><style>
body{font-family:system-ui,sans-serif;background:#0d0d10;color:#eee;margin:0;padding:20px}
h1{font-size:20px}label{display:block;margin:14px 0 6px;color:#aaa;font-size:14px}
input,select{width:100%;box-sizing:border-box;padding:12px;border-radius:10px;border:1px solid #333;background:#1a1a20;color:#fff;font-size:16px}
button{margin-top:22px;width:100%;padding:14px;border:0;border-radius:10px;background:#7c5cff;color:#fff;font-size:17px;font-weight:600}
.note{color:#888;font-size:12px;margin-top:16px}#custom{display:none}</style></head><body>
<h1>AI Subtitle Translation</h1>
<form method="post" action="$action">
<label>Provider</label><select name="provider" id="provider">$providers</select>
<div id="custom"><label>Base URL (OpenAI-compatible)</label><input name="baseUrl" placeholder="https://host/v1"></div>
<label>API key</label><input name="apiKey" type="password" autocomplete="off" required>
<label>Model</label><select name="model" id="model"></select>
<label>Custom model ID (optional)</label><input name="customModel" placeholder="e.g. gpt-4o-mini">
<label>Translate to</label><select name="target">$langs</select>
<label>Mode</label><select name="mode"><option value="full">Full subtitle in background</option><option value="windowed">While watching (rolling windows)</option></select>
<button type="submit">Send to TV</button></form>
<p class="note">Your key is sent only to your TV over your local network and stored encrypted on the TV.</p>
<script>var M={$modelsJs};var p=document.getElementById('provider'),m=document.getElementById('model');
function u(){m.innerHTML='';(M[p.value]||[]).forEach(function(x){var o=document.createElement('option');o.value=x[0];o.textContent=x[1];m.appendChild(o)});
document.getElementById('custom').style.display=p.value=='custom'?'block':'none'}p.onchange=u;u();</script></body></html>"""
    }

    fun result(ok: Boolean): String {
        val msg = if (ok) "Saved! You can close this page and return to the TV." else "Something went wrong. Please check the API key and try again."
        return """<!doctype html><html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"></head>
<body style="font-family:system-ui;background:#0d0d10;color:#eee;padding:24px;font-size:18px">$msg</body></html>"""
    }
}
