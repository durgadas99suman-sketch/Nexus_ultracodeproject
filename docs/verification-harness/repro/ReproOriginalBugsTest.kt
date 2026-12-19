package com.example

import com.example.agent.ActionEngine
import com.example.agent.ActionValidator
import com.example.agent.AgentOrchestrator
import com.example.agent.AgentPhase
import com.example.agent.AgentToolCall
import com.example.agent.DemoScenarioEngine
import com.example.agent.MemoryEngine
import com.example.agent.PlanningEngine
import com.example.agent.RecoveryEngine
import com.example.agent.ValidationResult
import com.example.agent.VerificationEngine
import com.example.agent.VisionEngine
import com.example.ai.AiProviderRegistry
import com.example.ai.AiProviderType
import com.example.ai.AiChatMessage
import com.example.ai.AiStreamEvent
import com.example.ai.GeminiProvider
import com.example.ai.OpenAiCompatibleProvider
import com.example.ai.ProviderConfig
import com.example.control.AppLauncher
import com.example.control.ScreenObservation
import com.example.control.UiBounds
import com.example.control.UiNodeInfo
import com.example.data.NexusMemoryRepository
import com.example.security.AndroidKeystoreVault
import com.example.security.EmergencyStopController
import com.example.security.InMemoryKeyVault
import com.example.security.PrivacyRedactor
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import okhttp3.OkHttpClient

/**
 * Each test asserts the CORRECT behaviour. Run against the ORIGINAL sources these are expected to FAIL (bug reproduced);
 * run against the audited sources they must PASS.
 */
class ReproOriginalBugsTest {

    @Before fun setUp() { EmergencyStopController.resetByUser() }
    @After fun tearDown() { EmergencyStopController.resetByUser() }

    private fun node(id: String, label: String, clickable: Boolean = true, editable: Boolean = false, b: UiBounds = UiBounds(100, 200, 400, 320), cls: String = "Button") =
        UiNodeInfo(id, cls, label, "", "", b, clickable, editable, false, true)

    private fun obs(nodes: List<UiNodeInfo>, pkg: String = "com.demo.app") =
        ScreenObservation(pkg, "Main", 1080, 2400, nodes)

    // ---------- R1: false-positive credential block on benign "typing" rationale ----------
    @Test fun `R1 type_text with rationale containing the word typing is NOT blocked as credential input`() {
        val o = obs(listOf(node("n_0", "Search", editable = true, cls = "EditText")))
        val res = ActionValidator.validate(
            AgentToolCall.TypeText("n_0", "weather tomorrow", "Search", "Typing the search query into the search box"), o, emergencyStopped = false)
        assertEquals("benign typing must be allowed", ValidationResult.Allowed, res)
    }

    // ---------- R2: substring matching redacts harmless nodes ----------
    @Test fun `R2 PrivacyRedactor does not flag harmless words that merely contain pin or otp`() {
        assertFalse(PrivacyRedactor.isSensitiveNode(false, "Shopping cart", null, null))
        assertFalse(PrivacyRedactor.isSensitiveNode(false, null, "Typing indicator", null))
        assertFalse(PrivacyRedactor.isSensitiveNode(false, null, null, "com.shop:id/mapping_view"))
        assertFalse(PrivacyRedactor.isSensitiveNode(false, "Footprint", null, null))
        // ...while real credential fields are still caught
        assertTrue(PrivacyRedactor.isSensitiveNode(false, "Enter your PIN", null, null))
        assertTrue(PrivacyRedactor.isSensitiveNode(false, null, "Password", null))
        assertTrue(PrivacyRedactor.isSensitiveNode(false, null, null, "com.bank:id/card_number_input"))
        assertTrue(PrivacyRedactor.isSensitiveNode(false, "One-time code", null, null))
    }

    // ---------- R3: tap_coordinates bypasses the sensitive-action confirmation gate ----------
    @Test fun `R3 tap_coordinates on a Delete button still requires confirmation`() {
        val del = node("n_2", "Delete account", b = UiBounds(100, 600, 500, 720))
        val o = obs(listOf(del))
        val res = ActionValidator.validate(
            AgentToolCall.TapCoordinates(300, 660, "tap the button"), o, emergencyStopped = false, confirmSensitiveActions = true)
        assertTrue("coordinate tap on a destructive control must not be silently allowed: $res", res !is ValidationResult.Allowed)
    }

    // ---------- R17: off-by-one allows taps exactly at screenWidth ----------
    @Test fun `R17 tap exactly at screen width is out of bounds`() {
        val res = ActionValidator.validate(AgentToolCall.TapCoordinates(1080, 100, "edge"), obs(emptyList()), emergencyStopped = false)
        assertTrue("x == screenWidth is outside the display: $res", res is ValidationResult.Blocked)
    }

    // ---------- R8: recovery taps Cancel/OK-like substrings ----------
    @Test fun `R8 RecoveryEngine never auto-taps destructive or look-alike labels`() {
        val cancelSub = obs(listOf(node("n_9", "Cancel subscription")))
        val r1 = RecoveryEngine().suggestRecovery(cancelSub, "no change", 1)
        assertFalse("recovery must not tap 'Cancel subscription': $r1", r1 is AgentToolCall.TapNode)

        val book = obs(listOf(node("n_8", "Book a table")))
        val r2 = RecoveryEngine().suggestRecovery(book, "no change", 1)
        assertFalse("'Book' contains 'ok' but is not a dismiss control: $r2", r2 is AgentToolCall.TapNode)
    }

    // ---------- R13: key mask reveals most of short keys ----------
    @Test fun `R13 masking a short key does not reveal 8 of 9 characters`() {
        val masked = AndroidKeystoreVault.maskApiKey("123456789")
        assertFalse("masked value leaks key material: $masked", masked.contains("1234") || masked.contains("6789"))
        // long keys keep the documented first4/last4 format
        assertEquals("gsk_••••cdef", AndroidKeystoreVault.maskApiKey("gsk_1234567890abcdef"))
    }

    // ---------- R5: registration racing with trigger must never leave a live job behind ----------
    @Test fun `R5 jobs registered concurrently with an emergency stop never survive it`() {
        repeat(200) {
            EmergencyStopController.resetByUser()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val jobs = CopyOnWriteArrayList<Job>()
            val go = CountDownLatch(1)
            val threads = (1..4).map {
                Thread {
                    go.await()
                    repeat(25) {
                        val j = scope.launch { delay(60_000) }
                        EmergencyStopController.registerJob(j)
                        jobs += j
                    }
                }.also { t -> t.start() }
            }
            val stopper = Thread { go.await(); EmergencyStopController.triggerEmergencyStop("race", "Test") }.also { it.start() }
            go.countDown()
            threads.forEach { it.join() }; stopper.join()
            val survivors = jobs.filter { it.isActive }
            scope.coroutineContext[Job]?.cancel()
            assertTrue("iteration $it: ${survivors.size} job(s) still active after Emergency Stop", survivors.isEmpty())
        }
    }

    // ---------- R6: orchestrator finalisation after Emergency Stop ----------
    private fun dummyContext(): android.content.Context {
        val f = sun.misc.Unsafe::class.java.getDeclaredField("theUnsafe"); f.isAccessible = true
        val u = f.get(null) as sun.misc.Unsafe
        return u.allocateInstance(android.content.ContextWrapper::class.java) as android.content.Context
    }

    private class Rig(val dao: FakeNexusDao, val orch: AgentOrchestrator, val scope: CoroutineScope, val stateCalls: CopyOnWriteArrayList<Pair<Boolean, String>>)

    private fun rig(): Rig {
        val dao = FakeNexusDao()
        val repo = NexusMemoryRepository(dao, InMemoryKeyVault())
        val demo = DemoScenarioEngine()
        val registry = AiProviderRegistry(emptyList())
        val calls = CopyOnWriteArrayList<Pair<Boolean, String>>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val orch = AgentOrchestrator(
            scope = scope, repository = repo, providerRegistry = registry,
            visionEngine = VisionEngine(demo), planningEngine = PlanningEngine(registry, demo),
            actionEngine = ActionEngine(AppLauncher(dummyContext()), demo), verificationEngine = VerificationEngine(),
            recoveryEngine = RecoveryEngine(), memoryEngine = MemoryEngine(repo), demoEngine = demo,
            onAutomationStateChanged = { running, s -> calls += running to s }
        )
        return Rig(dao, orch, scope, calls)
    }

    private fun startDemo(r: Rig) = r.orch.startAutomationTask(
        goal = "demo goal", config = ProviderConfig(AiProviderType.GEMINI), apiKey = "", demoMode = true,
        includeScreenshots = false, redactSensitive = true, confirmSensitiveActions = true, memoryEnabled = true)

    private fun awaitTrue(ms: Long, cond: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) { if (cond()) return true; Thread.sleep(25) }
        return cond()
    }

    @Test fun `R6 emergency stop during a task is recorded as EMERGENCY_STOPPED in the task history`() {
        val r = rig()
        startDemo(r)
        assertTrue("task should have started", awaitTrue(3000) { r.dao.lastTask() != null && r.orch.runtimeState.value.isRunning })
        Thread.sleep(150)
        EmergencyStopController.triggerEmergencyStop("test", "Test")
        val id = r.dao.lastTask()!!.id
        assertTrue("status must reach EMERGENCY_STOPPED but was ${r.dao.taskStatus(id)}", awaitTrue(3000) { r.dao.taskStatus(id) == "EMERGENCY_STOPPED" })
        assertEquals(AgentPhase.EMERGENCY_STOPPED, r.orch.runtimeState.value.phase)
        assertFalse(r.orch.runtimeState.value.isRunning)
        r.scope.coroutineContext[Job]?.cancel()
    }

    @Test fun `R6b user abort (stopGenerationOnly) must not leave the task stuck in RUNNING`() {
        val r = rig()
        startDemo(r)
        assertTrue(awaitTrue(3000) { r.dao.lastTask() != null && r.orch.runtimeState.value.isRunning })
        Thread.sleep(150)
        r.orch.stopGenerationOnly()
        val id = r.dao.lastTask()!!.id
        assertTrue("task stuck as ${r.dao.taskStatus(id)}", awaitTrue(3000) { r.dao.taskStatus(id) != "RUNNING" })
        r.scope.coroutineContext[Job]?.cancel()
    }

    // ---------- R10/R11/R12: providers ----------
    private fun withServer(handler: (com.sun.net.httpserver.HttpExchange) -> Unit, block: (String) -> Unit) {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex -> try { handler(ex) } catch (_: Throwable) { } finally { runCatching { ex.close() } } }
        server.executor = java.util.concurrent.Executors.newCachedThreadPool()
        server.start()
        try { block("http://127.0.0.1:${server.address.port}") } finally { server.stop(0) }
    }

    @Test fun `R10 cancelling the collector of a streaming chat closes the HTTP connection promptly`() {
        val clientGone = AtomicBoolean(false)
        withServer({ ex ->
            ex.responseHeaders.add("Content-Type", "text/event-stream")
            ex.sendResponseHeaders(200, 0)
            val out = ex.responseBody
            try {
                repeat(60) {
                    out.write("data: {\"choices\":[{\"delta\":{\"content\":\"x\"}}]}\n\n".toByteArray()); out.flush()
                    Thread.sleep(100)
                }
            } catch (e: java.io.IOException) { clientGone.set(true) }
        }) { base ->
            val provider = OpenAiCompatibleProvider(AiProviderType.OPENAI_COMPATIBLE, OkHttpClient())
            val cfg = ProviderConfig(AiProviderType.OPENAI_COMPATIBLE, baseUrl = "$base/v1")
            val got = CountDownLatch(1)
            val scope = CoroutineScope(Dispatchers.Default)
            val job = scope.launch {
                provider.streamChat(cfg, "", listOf(AiChatMessage(AiChatMessage.Role.USER, "hi"))).collect { if (it is AiStreamEvent.Delta) got.countDown() }
            }
            assertTrue(got.await(3, TimeUnit.SECONDS))
            job.cancel()
            assertTrue("server still streaming to a cancelled client after 2s", awaitTrue(2000) { clientGone.get() })
            scope.coroutineContext[Job]?.cancel()
        }
    }

    @Test fun `R11 Gemini API key is sent in a header and never in the URL`() {
        val seenUri = java.util.concurrent.atomic.AtomicReference<String>()
        val seenHeader = java.util.concurrent.atomic.AtomicReference<String>()
        withServer({ ex ->
            seenUri.set(ex.requestURI.toString()); seenHeader.set(ex.requestHeaders.getFirst("x-goog-api-key"))
            val body = "{\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"ok\"}]}}]}".toByteArray()
            ex.sendResponseHeaders(200, body.size.toLong()); ex.responseBody.write(body)
        }) { base ->
            val provider = GeminiProvider(OkHttpClient())
            val text = runBlocking {
                provider.complete(ProviderConfig(AiProviderType.GEMINI, baseUrl = "$base/v1beta"), "SECRET-KEY-123", listOf(AiChatMessage(AiChatMessage.Role.USER, "hi")))
            }
            assertEquals("ok", text)
            assertFalse("API key leaked into URL: ${seenUri.get()}", seenUri.get().contains("SECRET-KEY-123"))
            assertEquals("SECRET-KEY-123", seenHeader.get())
        }
    }

    @Test fun `R12 malformed base URL yields a failed test result instead of crashing`() {
        val provider = OpenAiCompatibleProvider(AiProviderType.OPENAI_COMPATIBLE, OkHttpClient())
        val res = runBlocking { provider.testConnection(ProviderConfig(AiProviderType.OPENAI_COMPATIBLE, baseUrl = "localhost:11434/v1"), "") }
        assertFalse(res.success)
        val gem = runBlocking { GeminiProvider(OkHttpClient()).testConnection(ProviderConfig(AiProviderType.GEMINI, baseUrl = "not a url"), "k") }
        assertFalse(gem.success)
    }
}
