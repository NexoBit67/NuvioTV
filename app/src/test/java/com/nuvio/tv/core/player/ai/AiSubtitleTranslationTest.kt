package com.nuvio.tv.core.player.ai

import com.nuvio.tv.core.server.AiConfigQrServer
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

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
    fun parallelGroups_prioritizePlaybackAndDoNotRepeatTheStartupBatch() = runTest {
        val cues = List(500) { AiSourceCue(it * 2000L, it * 2000L + 1800, "Line $it") }
        val committed = mutableListOf<Int>()
        val sizes = mutableListOf<Int>()
        var active = 0
        var peak = 0
        while (committed.size < cues.size) {
            val batches = AiBatchPlanner.plan(cues, { it in committed }, 0, AiTranslationMode.FULL)
            assertTrue(batches.isNotEmpty())
            AiBatchPlanner.translateNextGroup(
                batches, concurrency = 10,
                translate = { batch ->
                    active++
                    peak = maxOf(peak, active)
                    delay(1000L - batch.indices.first()) // Later chunks finish earlier.
                    active--
                    batch.indices.map { "Translation $it" }
                },
                commit = { batch, lines ->
                    assertEquals(batch.indices.map { "Translation $it" }, lines)
                    sizes += batch.indices.size
                    committed += batch.indices
                }
            )
        }
        assertEquals(4, peak)
        assertEquals(cues.indices.toList(), committed)
        assertEquals(AiBatchPlanner.FIRST_BATCH_SIZE, sizes.first())
        assertTrue(sizes.drop(1).dropLast(1).all { it == AiBatchPlanner.BATCH_SIZE })
        assertEquals(12, sizes.size)
    }

    @Test
    fun failedGroup_preservesSuccessfulTranslationsAndSkipsThemOnRetry() = runTest {
        val cues = List(90) { AiSourceCue(it * 1000L, it * 1000L + 900, "Line $it") }
        val done = mutableSetOf<Int>()
        fun plan() = AiBatchPlanner.plan(cues, { it in done }, 0, AiTranslationMode.FULL)
        val first = plan().first()
        val error = runCatching {
            AiBatchPlanner.translateNextGroup(
                plan(), concurrency = 4,
                translate = { batch ->
                    if (batch == first) throw AiTranslationException("Rate limited", 429)
                    batch.indices.map { "Translation $it" }
                },
                commit = { batch, _ -> done.addAll(batch.indices) }
            )
        }.exceptionOrNull()
        assertEquals(429, (error as AiTranslationException).httpCode)
        assertEquals(listOf(first), plan())
    }

    @Test
    fun incompleteReplies_areNotPaddedWithSourceDialogue() = runTest {
        val server = MockWebServer()
        server.start()
        try {
            repeat(3) {
                server.enqueue(MockResponse().setBody(
                    """{"choices":[{"message":{"content":"[\"Only one\"]"}}]}"""
                ))
            }
            val request = AiTranslationRequest(
                listOf("A", "B"), listOf("Before"), AiSubtitleModels.resolveTargetLanguage("he", null),
                "en", null, listOf("After")
            )
            val config = AiClientConfig(AiProvider.OPENAI, "test", "test", server.url("/v1").toString())
            val error = runCatching { AiTranslationClient().translate(config, request) }.exceptionOrNull()
            assertTrue(error is AiTranslationException)
            assertEquals(3, server.requestCount)
            val body = server.takeRequest().body.readUtf8()
            assertTrue(body.contains("Before") && body.contains("After"))
        } finally {
            server.shutdown()
        }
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

    @Test
    fun srtTime_usesAsciiDigitsUnderArabicLocale() {
        val prev = Locale.getDefault()
        try {
            Locale.setDefault(Locale("ar", "EG"))
            val formatted = AiBatchPlanner.srtTime(3_723_456L)
            assertEquals("01:02:03,456", formatted)
            assertTrue(formatted.all { it.code < 128 })
        } finally {
            Locale.setDefault(prev)
        }
    }

    @Test
    fun encryptedVault_pbkdf2FallbackMatchesAndRoundtripsEnvelope() {
        val salt = ByteArray(16) { (it + 1).toByte() }
        val derived = AiSubtitleEncryptedVault.deriveKey("test-pin-1234", salt, 10_000)
        val fallback = AiSubtitleEncryptedVault.pbkdf2HmacSha256(
            "test-pin-1234".toByteArray(Charsets.UTF_8),
            salt,
            10_000,
            32
        )
        assertEquals(32, fallback.size)
        assertArrayEquals(derived, fallback)

        val secret = """{"provider":"gemini","apiKeys":{"gemini":"AIzaTest123"}}"""
        val envelope = AiSubtitleEncryptedVault.encryptEnvelope(secret, "my-pin-9876", iterations = 10_000)
        val restored = AiSubtitleEncryptedVault.decryptEnvelope(envelope, "my-pin-9876")
        assertEquals(secret, restored)

        // Reject unsupported alg
        val badAlg = buildJsonObject {
            envelope.forEach { (k, v) -> put(k, v) }
            put("alg", JsonPrimitive("AES-128-CBC"))
        }
        assertTrue(runCatching { AiSubtitleEncryptedVault.decryptEnvelope(badAlg, "my-pin-9876") }.isFailure)

        // Reject out-of-range iterations instead of silently clamping
        val badIter = buildJsonObject {
            envelope.forEach { (k, v) -> put(k, v) }
            put("iter", JsonPrimitive(100))
        }
        assertTrue(runCatching { AiSubtitleEncryptedVault.decryptEnvelope(badIter, "my-pin-9876") }.isFailure)

        // Reject invalid IV length
        val badIv = buildJsonObject {
            envelope.forEach { (k, v) -> put(k, v) }
            put("iv", JsonPrimitive("AQID")) // 3 bytes != 12
        }
        assertTrue(runCatching { AiSubtitleEncryptedVault.decryptEnvelope(badIv, "my-pin-9876") }.isFailure)
    }

    @Test
    fun selectTopLatestModels_rejectsNegativeOpenRouterPricesAndKeepsBareOSeries() {
        val openRouterJson = """
            {
              "data": [
                {
                  "id": "openrouter/auto",
                  "name": "Auto Router",
                  "created": 1750000000,
                  "pricing": {"prompt": "-1", "completion": "-1"}
                },
                {
                  "id": "google/gemini-2.5-flash",
                  "name": "Gemini 2.5 Flash",
                  "created": 1749000000,
                  "pricing": {"prompt": "0.0000003", "completion": "0.0000025"}
                }
              ]
            }
        """.trimIndent()
        val orModels = AiSubtitleModels.selectTopLatestModels(AiProvider.OPENROUTER, openRouterJson, limit = 10)
        val auto = orModels.first { it.id == "openrouter/auto" }
        assertTrue(auto.inputPerMillion >= 0.0)
        assertTrue(auto.outputPerMillion >= 0.0)
        assertEquals(0.50, auto.inputPerMillion, 0.0001)
        assertEquals(2.0, auto.outputPerMillion, 0.0001)

        val openAiJson = """
            {
              "data": [
                {"id": "o1", "created": 1740000001},
                {"id": "o3", "created": 1740000002},
                {"id": "o4-mini", "created": 1740000003},
                {"id": "o4", "created": 1740000004},
                {"id": "gpt-6", "created": 1740000005},
                {"id": "whisper-1", "created": 1740000006}
              ]
            }
        """.trimIndent()
        val oaiModels = AiSubtitleModels.selectTopLatestModels(AiProvider.OPENAI, openAiJson, limit = 10)
        val ids = oaiModels.map { it.id }.toSet()
        assertTrue("o1" in ids)
        assertTrue("o3" in ids)
        assertTrue("o4" in ids)
        assertTrue("o4-mini" in ids)
        assertTrue("gpt-6" in ids)
        assertFalse("whisper-1" in ids)
        assertFalse(AiTranslationClient.supportsCustomTemperature("gpt-6"))
        assertFalse(AiTranslationClient.supportsCustomTemperature("gpt-6-mini"))
    }

    @Test
    fun simultaneousCues_preserveDistinctKeysAndSrtEntries() {
        val cueA = AiSourceCue(startMs = 5_000L, endMs = 8_000L, text = "Speaker A")
        val cueB = AiSourceCue(startMs = 5_000L, endMs = 8_000L, text = "Speaker B")
        assertNotEquals(cueA.key, cueB.key)

        val translated = mapOf(
            cueA.key to "דובר א",
            cueB.key to "דובר ב",
        )
        val srt = AiBatchPlanner.buildSrt(listOf(cueA, cueB), translated)
        assertTrue(srt.contains("דובר א"))
        assertTrue(srt.contains("דובר ב"))
    }

    @Test
    fun translationClient_filtersGeminiThoughtsAndAnthropicNonTextAndTestConnectionSkipsJsonMime() = runTest {
        val server = MockWebServer()
        server.start()
        try {
            val baseUrl = server.url("/v1").toString().trimEnd('/')
            val client = AiTranslationClient(OkHttpClient())
            val target = AiSubtitleModels.resolveTargetLanguage("he", null)
            val req = AiTranslationRequest(
                lines = listOf("Hi"),
                contextLines = emptyList(),
                targetLanguage = target,
                sourceLanguageHint = "en",
                titleHint = null,
            )

            // Gemini thinking part + models/ prefix stripping
            server.enqueue(
                MockResponse().setBody(
                    """{"candidates":[{"content":{"parts":[{"thought":true,"text":"thinking..."},{"text":"[\"היי\"]"}]}}]}"""
                )
            )
            val gemOut = client.translate(
                AiClientConfig(AiProvider.GEMINI, "k", "models/gemini-2.5-flash", baseUrl),
                req
            )
            assertEquals(listOf("היי"), gemOut)
            val gemReq = server.takeRequest()
            assertTrue(gemReq.path!!.endsWith("/models/gemini-2.5-flash:generateContent"))
            assertFalse(gemReq.path!!.contains("models/models/"))

            // Gemini testConnection does not send responseMimeType=application/json
            server.enqueue(
                MockResponse().setBody(
                    """{"candidates":[{"content":{"parts":[{"text":"OK"}]}}]}"""
                )
            )
            val testRes = client.testConnection(
                AiClientConfig(AiProvider.GEMINI, "k", "gemini-2.5-flash", baseUrl)
            )
            assertTrue(testRes.isSuccess)
            assertEquals("OK", testRes.getOrNull())
            val testReq = server.takeRequest()
            assertFalse(testReq.body.readUtf8().contains("application/json"))

            // Anthropic thinking block filtered out
            server.enqueue(
                MockResponse().setBody(
                    """{"content":[{"type":"thinking","thinking":"hmm","text":"wrong"},{"type":"text","text":"[\"היי\"]"}]}"""
                )
            )
            val antOut = client.translate(
                AiClientConfig(AiProvider.ANTHROPIC, "k", "claude-sonnet-4-5", baseUrl),
                req
            )
            assertEquals(listOf("היי"), antOut)
        } finally {
            server.shutdown()
        }
    }
}
