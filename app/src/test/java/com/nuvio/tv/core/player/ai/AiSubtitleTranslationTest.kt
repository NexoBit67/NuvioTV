package com.nuvio.tv.core.player.ai

import com.nuvio.tv.core.server.AiConfigQrServer
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.net.HttpURLConnection
import java.net.URL

class AiSubtitleTranslationTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun costEstimator_scalesWithLineCountAndFormatsUsd() {
        val lines = List(500) { "Hello there, how are you doing today?" }
        val est = AiCostEstimator.estimate(lines, AiProvider.GEMINI, "gemini-2.5-flash-lite", "he")
        assertEquals(500, est.cueCount)
        assertTrue(est.inputTokens > 5_000)
        assertTrue(est.outputTokens > est.inputTokens)
        assertTrue(est.costUsd > 0.0 && est.costUsd < 0.05)
        assertEquals("$0.00", AiCostEstimator.formatUsd(0.0))
        assertEquals("< $0.01", AiCostEstimator.formatUsd(0.003))
        assertEquals("$0.12", AiCostEstimator.formatUsd(0.123))
    }

    @Test
    fun rtlFormatter_prefixesHebrewLinesOnly() {
        val he = AiRtlFormatter.format("שלום!\nמה קורה?", "he")
        assertEquals("\u200Fשלום!\n\u200Fמה קורה?", he)
        val en = AiRtlFormatter.format("Hello!", "en")
        assertEquals("Hello!", en)
    }

    @Test
    fun batchPlanner_prioritizesPlayheadThenWrapsInFullMode() {
        val cues = List(80) { i ->
            AiSourceCue(startMs = i * 5_000L, endMs = i * 5_000L + 4_000L, text = "Line $i")
        }
        val fullBatches = AiBatchPlanner.plan(cues, isDone = { false }, positionMs = 200_000L, mode = AiTranslationMode.FULL)
        assertTrue(fullBatches.isNotEmpty())
        // First batch starts at cue 39 (2s lookback from 200_000ms) and has size FIRST_BATCH_SIZE.
        assertEquals(39, fullBatches.first().indices.first())
        assertEquals(AiBatchPlanner.FIRST_BATCH_SIZE, fullBatches.first().indices.size)
        assertEquals(listOf(36, 37, 38), fullBatches.first().contextIndices)
        // All 80 cues are covered across batches.
        assertEquals(80, fullBatches.sumOf { it.indices.size })

        val windowedBatches = AiBatchPlanner.plan(
            cues,
            isDone = { false },
            positionMs = 200_000L,
            mode = AiTranslationMode.WINDOWED,
            windowMs = 60_000L,
        )
        assertTrue(windowedBatches.all { b -> b.indices.all { cues[it].startMs <= 260_000L } })
        assertFalse(windowedBatches.any { b -> b.indices.any { it < 39 } })
    }

    @Test
    fun parseTranslationArray_handlesFencedJsonAndWrapperObjects() {
        assertEquals(
            listOf("שלום", "עולם"),
            AiTranslationClient.parseTranslationArray("```json\n[\"שלום\", \"עולם\"]\n```")
        )
        assertEquals(
            listOf("אחד", "שתיים"),
            AiTranslationClient.parseTranslationArray("""{"translations":["אחד","שתיים"]}""")
        )
    }

    @Test
    fun subtitleCache_persistsAndClearsEntries() {
        val cache = AiSubtitleCache(tempFolder.newFolder("ai_cache"))
        val key = cache.cacheKey("addon:https://example.com/sub.srt", "he", "gemini-2.5-flash-lite")
        cache.save(key, "he", "gemini-2.5-flash-lite", mapOf("1000:3000" to "שלום"))
        val loaded = cache.load(key)
        assertEquals("שלום", loaded["1000:3000"])
        assertEquals(1, cache.clear())
        assertTrue(cache.load(key).isEmpty())
    }

    @Test
    fun translationClient_supportsGeminiOpenAiAndAnthropic() = runTest {
        val server = MockWebServer()
        server.start()
        try {
            val baseUrl = server.url("/v1").toString().trimEnd('/')
            val client = AiTranslationClient(OkHttpClient())
            val target = AiSubtitleModels.resolveTargetLanguage("he", null)
            val req = AiTranslationRequest(
                lines = listOf("Hello", "Goodbye"),
                contextLines = listOf("Earlier"),
                targetLanguage = target,
                sourceLanguageHint = "en",
                titleHint = "Test Movie",
            )

            // Gemini
            server.enqueue(
                MockResponse().setBody(
                    """{"candidates":[{"content":{"parts":[{"text":"[\"שלום\",\"להתראות\"]"}]}}]}"""
                )
            )
            val geminiOut = client.translate(
                AiClientConfig(AiProvider.GEMINI, "gem-key", "gemini-2.5-flash-lite", baseUrl),
                req
            )
            assertEquals(listOf("שלום", "להתראות"), geminiOut)
            val gemReq = server.takeRequest()
            assertEquals("gem-key", gemReq.getHeader("x-goog-api-key"))
            assertTrue(gemReq.path!!.contains("gemini-2.5-flash-lite:generateContent"))

            // OpenAI
            server.enqueue(
                MockResponse().setBody(
                    """{"choices":[{"message":{"content":"[\"שלום\",\"להתראות\"]"}}]}"""
                )
            )
            val openAiOut = client.translate(
                AiClientConfig(AiProvider.OPENAI, "oai-key", "gpt-4o-mini", baseUrl),
                req
            )
            assertEquals(listOf("שלום", "להתראות"), openAiOut)
            val oaiReq = server.takeRequest()
            assertEquals("Bearer oai-key", oaiReq.getHeader("Authorization"))
            assertTrue(oaiReq.path!!.endsWith("/chat/completions"))

            // Anthropic
            server.enqueue(
                MockResponse().setBody(
                    """{"content":[{"type":"text","text":"[\"שלום\",\"להתראות\"]"}]}"""
                )
            )
            val claudeOut = client.translate(
                AiClientConfig(AiProvider.ANTHROPIC, "ant-key", "claude-3-5-haiku-latest", baseUrl),
                req
            )
            assertEquals(listOf("שלום", "להתראות"), claudeOut)
            val antReq = server.takeRequest()
            assertEquals("ant-key", antReq.getHeader("x-api-key"))
            assertEquals("2023-06-01", antReq.getHeader("anthropic-version"))
            assertTrue(antReq.path!!.endsWith("/messages"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun qrServer_rejectsInvalidTokenAndAcceptsOneTimePost() {
        var receivedKey: String? = null
        val server = AiConfigQrServer.startOnAvailablePort(
            onSubmitted = { receivedKey = it.apiKey },
            startPort = 18110,
        )
        assertNotNull(server)
        try {
            val port = server!!.listeningPort
            val badConn = URL("http://127.0.0.1:$port/pair/wrong").openConnection() as HttpURLConnection
            assertEquals(404, badConn.responseCode)

            val goodGet = URL("http://127.0.0.1:$port/pair/${server.token}").openConnection() as HttpURLConnection
            assertEquals(200, goodGet.responseCode)

            val post = URL("http://127.0.0.1:$port/pair/${server.token}").openConnection() as HttpURLConnection
            post.requestMethod = "POST"
            post.doOutput = true
            post.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            post.outputStream.use { it.write("provider=gemini&apiKey=test-secret-123&mode=windowed".toByteArray()) }
            assertEquals(200, post.responseCode)
            assertEquals("test-secret-123", receivedKey)
            assertTrue(server.consumed)

            // Reusing the token after submission returns 404.
            val reuse = URL("http://127.0.0.1:$port/pair/${server.token}").openConnection() as HttpURLConnection
            assertEquals(404, reuse.responseCode)
        } finally {
            server?.stop()
        }
    }
}
