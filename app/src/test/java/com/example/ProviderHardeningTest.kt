package com.example

import com.example.HttpTestSupport.respondJson
import com.example.HttpTestSupport.withServer
import com.example.ai.AiChatMessage
import com.example.ai.AiProviderException
import com.example.ai.AiProviderType
import com.example.ai.AiStreamEvent
import com.example.ai.GeminiProvider
import com.example.ai.OpenAiCompatibleProvider
import com.example.ai.ProviderConfig
import com.example.security.EmergencyStopController
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class ProviderHardeningTest {

    @Before fun setUp() { EmergencyStopController.resetForTesting() }
    @After fun tearDown() { EmergencyStopController.resetForTesting() }

    private val client = OkHttpClient()
    private fun openAi() = OpenAiCompatibleProvider(AiProviderType.OPENAI_COMPATIBLE, client)
    private fun groq() = OpenAiCompatibleProvider(AiProviderType.GROQ, client)
    private fun gemini() = GeminiProvider(client)
    private fun user(text: String) = listOf(AiChatMessage(AiChatMessage.Role.USER, text))
    private fun oaCfg(base: String) = ProviderConfig(AiProviderType.OPENAI_COMPATIBLE, baseUrl = "$base/v1")
    private fun gemCfg(base: String, streaming: Boolean = true) =
        ProviderConfig(AiProviderType.GEMINI, baseUrl = "$base/v1beta", streamingEnabled = streaming)

    private val oaOk = "{\"choices\":[{\"message\":{\"content\":\"ok\"}}]}"
    private val gemOk = "{\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"ok\"}]}}]}"

    // ============================================== Gemini key handling ===========================================
    @Test fun `Gemini API key travels in a header and never in the URL (complete, test, stream)`() {
        val uris = CopyOnWriteArrayList<String>()
        val keys = CopyOnWriteArrayList<String?>()
        withServer({ ex ->
            uris += ex.requestURI.toString(); keys += ex.requestHeaders.getFirst("x-goog-api-key")
            if (ex.requestURI.path.contains("streamGenerateContent")) {
                ex.responseHeaders.add("Content-Type", "text/event-stream")
                ex.sendResponseHeaders(200, 0)
                ex.responseBody.write("data: {\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"Hel\"}]}}]}\n\ndata: {\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"lo\"}]}}]}\n\n".toByteArray())
            } else if (ex.requestMethod == "GET") ex.respondJson(200, "{}") else ex.respondJson(200, gemOk)
        }) { base ->
            val p = gemini()
            runBlocking {
                assertEquals("ok", p.complete(gemCfg(base), "SECRET-KEY-123", user("hi"), jsonMode = false))
                assertTrue(p.testConnection(gemCfg(base), "SECRET-KEY-123").success)
                val events = p.streamChat(gemCfg(base), "SECRET-KEY-123", user("hi")).toList()
                assertEquals("Hello", (events.last() as AiStreamEvent.Completed).fullText)
            }
        }
        assertEquals(3, uris.size)
        uris.forEach { assertFalse("key leaked into URL: $it", it.contains("SECRET-KEY-123") || it.contains("key=")) }
        keys.forEach { assertEquals("SECRET-KEY-123", it) }
    }

    @Test fun `OpenAI-style providers send a Bearer header and a keyless local server gets none`() {
        val auth = CopyOnWriteArrayList<String?>()
        withServer({ ex -> auth += ex.requestHeaders.getFirst("Authorization"); ex.respondJson(200, oaOk) }) { base ->
            runBlocking {
                assertEquals("ok", groq().complete(ProviderConfig(AiProviderType.GROQ, baseUrl = "$base/openai/v1"), "gsk_test_key_value", user("x"), false))
                assertEquals("ok", openAi().complete(oaCfg(base), "", user("x"), false))
            }
        }
        assertEquals(listOf<String?>("Bearer gsk_test_key_value", null), auth.toList())
    }

    // ============================================== bad configuration never crashes ===============================
    @Test fun `malformed or unsafe base URLs produce clean failures instead of exceptions`() {
        val bad = listOf("localhost:11434/v1", "not a url", "ftp://host/v1", "https://user:pw@host/v1", "http://example.com/v1", "http://192.168.1.5:11434/v1")
        for (url in bad) {
            val cfg = ProviderConfig(AiProviderType.OPENAI_COMPATIBLE, baseUrl = url)
            val test = runBlocking { openAi().testConnection(cfg, "") }
            assertFalse("testConnection('$url')", test.success)
            assertTrue(test.message.isNotBlank())
            val events = runBlocking { openAi().streamChat(cfg, "", user("hi")).toList() }
            assertTrue("stream('$url') must yield one Error event but was $events", events.size == 1 && events[0] is AiStreamEvent.Error)
            try {
                runBlocking { openAi().complete(cfg, "", user("hi"), false) }
                throw AssertionError("complete('$url') should have thrown AiProviderException")
            } catch (e: AiProviderException) { /* expected: a normal, catchable error */ }
        }
        val g = runBlocking { gemini().testConnection(ProviderConfig(AiProviderType.GEMINI, baseUrl = "not a url"), "k") }
        assertFalse(g.success)
    }

    @Test fun `a key containing a line break is rejected before any request is made`() {
        var hit = false
        withServer({ ex -> hit = true; ex.respondJson(200, oaOk) }) { base ->
            try {
                runBlocking { groq().complete(ProviderConfig(AiProviderType.GROQ, baseUrl = "$base/v1"), "sk-abc\ndef", user("x"), false) }
                throw AssertionError("expected AiProviderException")
            } catch (e: AiProviderException) {
                assertTrue(e.message!!.contains("API key"))
            }
        }
        assertFalse(hit)
    }

    @Test fun `Gemini model ids that could alter the URL path are rejected`() {
        withServer({ ex -> ex.respondJson(200, gemOk) }) { base ->
            for (m in listOf("gemini-2.5-flash/../../x", "a b", "m?x=1", "")) {
                val res = runBlocking { gemini().testConnection(ProviderConfig(AiProviderType.GEMINI, baseUrl = "$base/v1beta", model = m), "k") }
                assertFalse("model '$m'", res.success)
            }
            // "models/<id>" is accepted and normalised
            val ok = runBlocking { gemini().testConnection(ProviderConfig(AiProviderType.GEMINI, baseUrl = "$base/v1beta", model = "models/gemini-2.5-flash"), "k") }
            assertTrue(ok.success)
        }
    }

    // ============================================== error mapping =================================================
    @Test fun `HTTP errors become readable messages with the provider's own explanation`() {
        withServer({ ex -> ex.respondJson(401, "{\"error\":{\"message\":\"Incorrect API key provided\"}}") }) { base ->
            val t = runBlocking { groq().testConnection(ProviderConfig(AiProviderType.GROQ, baseUrl = "$base/v1"), "gsk_bad_key_value_1234567890") }
            assertFalse(t.success)
            assertEquals(401, t.httpCode)
            assertTrue(t.message, t.message.contains("401") || t.message.contains("API key", ignoreCase = true))
            try {
                runBlocking { groq().complete(ProviderConfig(AiProviderType.GROQ, baseUrl = "$base/v1"), "gsk_bad_key_value_1234567890", user("x"), false) }
                throw AssertionError("expected AiProviderException")
            } catch (e: AiProviderException) {
                assertEquals(401, e.httpCode)
            }
        }
    }

    @Test fun `an empty model answer is reported instead of being returned as an empty plan`() {
        withServer({ ex -> ex.respondJson(200, "{\"choices\":[{\"message\":{\"content\":\"\"}}]}") }) { base ->
            try {
                runBlocking { openAi().complete(oaCfg(base), "", user("x"), true) }
                throw AssertionError("expected AiProviderException")
            } catch (e: AiProviderException) {
                assertTrue(e.message!!, e.message!!.contains("empty response"))
            }
        }
        withServer({ ex -> ex.respondJson(200, "{\"promptFeedback\":{\"blockReason\":\"SAFETY\"},\"candidates\":[]}") }) { base ->
            try {
                runBlocking { gemini().complete(gemCfg(base), "k", user("x"), true) }
                throw AssertionError("expected AiProviderException")
            } catch (e: AiProviderException) {
                assertTrue(e.message!!, e.message!!.contains("blocked") && e.message!!.contains("SAFETY"))
            }
        }
    }

    // ============================================== streaming =====================================================
    @Test fun `SSE stream yields deltas then a Completed event with the full text`() {
        withServer({ ex ->
            ex.responseHeaders.add("Content-Type", "text/event-stream")
            ex.sendResponseHeaders(200, 0)
            val body = ": keep-alive comment\n\n" +
                "data: {\"choices\":[{\"delta\":{\"content\":\"Hel\"}}]}\n\n" +
                "data: {\"choices\":[{\"delta\":{\"content\":\"lo\"}}]}\n\n" +
                "data: [DONE]\n\n"
            ex.responseBody.write(body.toByteArray())
        }) { base ->
            val events = runBlocking { openAi().streamChat(oaCfg(base), "", user("hi")).toList() }
            assertEquals(listOf("Hel", "lo"), events.filterIsInstance<AiStreamEvent.Delta>().map { it.chunk })
            assertEquals("Hello", (events.last() as AiStreamEvent.Completed).fullText)
        }
    }

    @Test fun `non-streaming configuration still yields Delta then Completed`() {
        withServer({ ex -> ex.respondJson(200, oaOk) }) { base ->
            val cfg = ProviderConfig(AiProviderType.OPENAI_COMPATIBLE, baseUrl = "$base/v1", streamingEnabled = false)
            val events = runBlocking { openAi().streamChat(cfg, "", user("hi")).toList() }
            assertEquals(2, events.size)
            assertEquals("ok", (events.last() as AiStreamEvent.Completed).fullText)
        }
    }

    @Test fun `a server error during streaming becomes one Error event carrying the HTTP code`() {
        withServer({ ex -> ex.respondJson(500, "{\"error\":{\"message\":\"upstream exploded\"}}") }) { base ->
            val events = runBlocking { openAi().streamChat(oaCfg(base), "", user("hi")).toList() }
            val err = events.single() as AiStreamEvent.Error
            assertEquals(500, err.code)
        }
    }

    @Test fun `cancelling the collector closes the HTTP connection promptly (no draining of the whole stream)`() {
        val clientGone = AtomicBoolean(false)
        withServer({ ex ->
            ex.responseHeaders.add("Content-Type", "text/event-stream")
            ex.sendResponseHeaders(200, 0)
            val out = ex.responseBody
            try {
                repeat(80) {
                    out.write("data: {\"choices\":[{\"delta\":{\"content\":\"x\"}}]}\n\n".toByteArray()); out.flush()
                    Thread.sleep(100)
                }
            } catch (e: java.io.IOException) { clientGone.set(true) }
        }) { base ->
            val got = CountDownLatch(1)
            val scope = CoroutineScope(Dispatchers.Default)
            val job = scope.launch {
                openAi().streamChat(oaCfg(base), "", user("hi")).collect { if (it is AiStreamEvent.Delta) got.countDown() }
            }
            assertTrue(got.await(3, TimeUnit.SECONDS))
            job.cancel()
            assertTrue("server kept streaming to a cancelled client", awaitUntil(2_500) { clientGone.get() })
            scope.coroutineContext[Job]?.cancel()
        }
    }

    @Test fun `an Emergency Stop in the middle of a stream ends it with an explicit Error event`() {
        withServer({ ex ->
            ex.responseHeaders.add("Content-Type", "text/event-stream")
            ex.sendResponseHeaders(200, 0)
            val out = ex.responseBody
            try {
                repeat(100) {
                    out.write("data: {\"choices\":[{\"delta\":{\"content\":\"x\"}}]}\n\n".toByteArray()); out.flush()
                    Thread.sleep(100)
                }
            } catch (_: java.io.IOException) { }
        }) { base ->
            val events = CopyOnWriteArrayList<AiStreamEvent>()
            val first = CountDownLatch(1)
            val scope = CoroutineScope(Dispatchers.Default)
            val job = scope.launch {
                openAi().streamChat(oaCfg(base), "", user("hi")).collect { events += it; first.countDown() }
            }
            assertTrue(first.await(3, TimeUnit.SECONDS))
            EmergencyStopController.triggerEmergencyStop("mid-stream", "Test")
            val finished = runBlocking { kotlinx.coroutines.withTimeoutOrNull(3_000) { job.join(); true } }
            scope.coroutineContext[Job]?.cancel()
            assertEquals(true, finished)
            val last = events.last()
            assertTrue("last event was $last", last is AiStreamEvent.Error && last.message.contains("Emergency Stop"))
            assertTrue(events.none { it is AiStreamEvent.Completed })
        }
    }

    @Test fun `request payload builders are unchanged (JSON mode and system prompt placement)`() {
        val payload = gemini().buildGeminiPayload(
            listOf(AiChatMessage(AiChatMessage.Role.SYSTEM, "sys"), AiChatMessage(AiChatMessage.Role.USER, "u"), AiChatMessage(AiChatMessage.Role.ASSISTANT, "a")),
            jsonMode = true
        )
        @Suppress("UNCHECKED_CAST")
        val contents = payload["contents"] as List<Map<String, Any?>>
        assertEquals(listOf("user", "model"), contents.map { it["role"] })
        assertTrue(payload.containsKey("systemInstruction"))
        assertNull(openAi().buildChatPayload(ProviderConfig(AiProviderType.OPENAI_COMPATIBLE), user("x"), stream = false, jsonMode = true)["response_format"])
    }
}
