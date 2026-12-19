package com.example

import com.example.HttpTestSupport.respondJson
import com.example.HttpTestSupport.withServer
import com.example.agent.AgentPhase
import com.example.agent.AgentPlanResponse
import com.example.agent.AgentToolCall
import com.example.ai.AiChatMessage
import com.example.ai.AiProviderException
import com.example.ai.AiProviderType
import com.example.ai.GeminiProvider
import com.example.ai.OpenAiCompatibleProvider
import com.example.ai.ProviderConfig
import com.example.security.EmergencyStopActiveException
import com.example.security.EmergencyStopController
import com.example.security.launchStoppable
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Regression tests for the Emergency Stop (highest-priority safety feature).
 *
 * Maps to the audit checklist:
 *  - works without internet / independent of the AI provider ......... "stop is purely local", stuck-request tests
 *  - cancels ongoing automation ......................................... "stop mid task", "stuck planning request"
 *  - clears queued actions / prevents new actions after activation ... "no action after stop", "start refused"
 *  - works if an AI request gets stuck .................................. stuck planner + stuck HTTP request tests
 *  - persistent notification path ........................................ AutomationForegroundService (needs a device; see report)
 *  - restart never silently resumes ..................................... "reset does not resume", INTERRUPTED sweep
 */
class EmergencyStopRegressionTest {

    private var rig: Rig? = null

    @Before fun setUp() { EmergencyStopController.resetForTesting() }

    @After fun tearDown() {
        rig?.close()
        EmergencyStopController.resetForTesting()
    }

    private fun newRig(realEngines: Boolean = false): Rig = Rig(realEngines = realEngines).also { rig = it }
    private fun Rig.awaitFinished(ms: Long = 8_000L) = awaitUntil(ms) { serviceCalls.any { it == (false to "Idle") } }

    // =============================================== controller primitives ========================================

    @Test fun `jobs registered concurrently with an emergency stop never survive it`() {
        repeat(150) { iteration ->
            EmergencyStopController.resetForTesting()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val jobs = CopyOnWriteArrayList<Job>()
            val go = CountDownLatch(1)
            val workers = (1..4).map {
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
            workers.forEach { it.join() }
            stopper.join()
            val survivors = jobs.filter { it.isActive }
            scope.coroutineContext[Job]?.cancel()
            assertTrue("iteration $iteration: ${survivors.size} job(s) survived the Emergency Stop", survivors.isEmpty())
        }
    }

    @Test fun `a job launched after the stop never runs a single instruction`() {
        EmergencyStopController.triggerEmergencyStop("t", "Test")
        val ran = AtomicBoolean(false)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val job = scope.launchStoppable { ran.set(true) }
        runBlocking { job.join() }
        assertTrue(job.isCancelled)
        assertFalse("body must not execute while stopped", ran.get())
        scope.coroutineContext[Job]?.cancel()
    }

    @Test fun `an HTTP call registered after the stop is cancelled immediately`() {
        EmergencyStopController.triggerEmergencyStop("t", "Test")
        val call = OkHttpClient().newCall(Request.Builder().url("http://127.0.0.1:9/never").build())
        EmergencyStopController.registerCall(call)
        assertTrue(call.isCanceled())
    }

    @Test fun `a second stop keeps the first reason and source`() {
        EmergencyStopController.triggerEmergencyStop("first", "Notification")
        EmergencyStopController.triggerEmergencyStop("second", "UI")
        val s = EmergencyStopController.state.value
        assertEquals("first", s.reason)
        assertEquals("Notification", s.source)
    }

    @Test fun `reset listeners fire on reset only and the latch is released`() {
        var resets = 0
        EmergencyStopController.addResetListener { resets++ }
        EmergencyStopController.triggerEmergencyStop("t", "Test")
        assertEquals(0, resets)
        EmergencyStopController.resetByUser()
        assertEquals(1, resets)
        assertFalse(EmergencyStopController.isStopped)
    }

    @Test fun `cooperative checkpoint throws a CancellationException while stopped`() {
        EmergencyStopController.throwIfStopped() // fine while not stopped
        EmergencyStopController.triggerEmergencyStop("t", "Test")
        try {
            EmergencyStopController.throwIfStopped()
            throw AssertionError("expected EmergencyStopActiveException")
        } catch (e: EmergencyStopActiveException) {
            assertTrue(e is CancellationException)
        }
    }

    @Test fun `stop needs no network and no provider (pure local latch)`() {
        // No provider registered, no key, no connectivity assumption: the latch + listeners are the whole mechanism.
        val r = newRig()
        EmergencyStopController.triggerEmergencyStop("offline", "Test")
        assertTrue(EmergencyStopController.isStopped)
        assertEquals(AgentPhase.EMERGENCY_STOPPED, r.orch.runtimeState.value.phase)
        assertTrue("service teardown callback must run", r.serviceCalls.any { !it.first })
    }

    // =============================================== orchestrator =================================================

    @Test fun `stop mid-task is recorded as EMERGENCY_STOPPED and no further action executes`() {
        val r = newRig(realEngines = true)
        r.startDemo()
        assertTrue(awaitUntil(5_000) { r.dao.lastTask() != null && r.orch.runtimeState.value.isRunning })
        Thread.sleep(150)
        EmergencyStopController.triggerEmergencyStop("test", "Test")
        val id = r.dao.lastTask()!!.id
        assertTrue("status was ${r.dao.taskStatus(id)}", awaitUntil(5_000) { r.dao.taskStatus(id) == "EMERGENCY_STOPPED" })
        assertEquals(AgentPhase.EMERGENCY_STOPPED, r.orch.runtimeState.value.phase)
        assertFalse(r.orch.runtimeState.value.isRunning)
        assertTrue(r.awaitFinished())
        val logsAtStop = r.dao.logs.value.size
        Thread.sleep(800)
        assertEquals("no new action/vision log may appear after the stop", logsAtStop, r.dao.logs.value.size)
    }

    @Test fun `stop while the AI request is stuck ends the task and nothing is executed`() {
        val r = newRig()
        r.planner.thenSuspend { awaitCancellation() } // a model that never answers
        r.startLive()
        assertTrue(awaitUntil { r.planner.planCount.get() == 1 })
        EmergencyStopController.triggerEmergencyStop("stuck", "Test")
        assertTrue(r.awaitFinished(3_000))
        assertEquals("EMERGENCY_STOPPED", r.status())
        assertTrue(r.actions.executed.isEmpty())
    }

    @Test fun `stop while a NON-cooperative blocking request is stuck flips the state immediately and executes nothing`() {
        val r = newRig()
        r.planner.thenSuspend {
            withContext(Dispatchers.IO) { Thread.sleep(2_500) } // like a blocking socket read that ignores cancellation
            AgentPlanResponse("late answer", emptyList(), AgentToolCall.TapNode("n_0", "Continue", "tap"))
        }
        r.startLive()
        assertTrue(awaitUntil { r.planner.planCount.get() == 1 })
        EmergencyStopController.triggerEmergencyStop("stuck", "Test")
        // The UI/state must not wait for the stuck request:
        assertEquals(AgentPhase.EMERGENCY_STOPPED, r.orch.runtimeState.value.phase)
        assertFalse(r.orch.runtimeState.value.isRunning)
        // ...and when the late answer finally arrives it must be discarded, never executed:
        assertTrue(r.awaitFinished(8_000))
        assertTrue("a late AI answer must never be executed after Emergency Stop", r.actions.executed.isEmpty())
        assertEquals("EMERGENCY_STOPPED", r.status())
    }

    @Test fun `stop while waiting for a confirmation executes nothing`() {
        val r = newRig()
        r.vision.current = Obs.screen(Obs.node("n_0", "Delete draft"))
        r.planner.then(AgentToolCall.TapNode("n_0", "Delete draft", "remove the draft"))
        r.startLive()
        assertTrue(awaitUntil { r.orch.runtimeState.value.phase == AgentPhase.AWAITING_CONFIRMATION })
        EmergencyStopController.triggerEmergencyStop("stop", "Test")
        assertTrue(r.awaitFinished())
        assertTrue(r.actions.executed.isEmpty())
        assertEquals("EMERGENCY_STOPPED", r.status())
        // an approval arriving afterwards is ignored
        r.orch.resolveConfirmation(true)
        Thread.sleep(200)
        assertTrue(r.actions.executed.isEmpty())
    }

    @Test fun `no task can start while the stop is latched and no task row is created`() {
        val r = newRig()
        EmergencyStopController.triggerEmergencyStop("latched", "Test")
        r.planner.then(AgentToolCall.CompleteTask("x", "x"))
        r.startLive()
        Thread.sleep(300)
        assertEquals(0, r.dao.tasks.value.size)
        assertEquals(0, r.planner.planCount.get())
        assertEquals(AgentPhase.EMERGENCY_STOPPED, r.orch.runtimeState.value.phase)
    }

    @Test fun `resetting the stop does not resume or restart anything`() {
        val r = newRig()
        r.planner.thenSuspend { awaitCancellation() }
        r.startLive()
        assertTrue(awaitUntil { r.planner.planCount.get() == 1 })
        EmergencyStopController.triggerEmergencyStop("stop", "Test")
        assertTrue(r.awaitFinished())
        val plansAtStop = r.planner.planCount.get()
        EmergencyStopController.resetByUser()
        Thread.sleep(600)
        assertEquals(plansAtStop, r.planner.planCount.get())
        assertEquals(AgentPhase.IDLE, r.orch.runtimeState.value.phase)
        assertFalse(r.orch.runtimeState.value.isRunning)
        assertEquals("EMERGENCY_STOPPED", r.status())
        assertTrue(r.actions.executed.isEmpty())
    }

    // =============================================== HTTP: stuck requests =========================================

    @Test fun `stop cancels an in-flight request to a server that never answers (OpenAI-compatible)`() {
        val release = CountDownLatch(1)
        withServer({ release.await(20, TimeUnit.SECONDS) }) { base ->
            val provider = OpenAiCompatibleProvider(AiProviderType.OPENAI_COMPATIBLE, OkHttpClient())
            val cfg = ProviderConfig(AiProviderType.OPENAI_COMPATIBLE, baseUrl = "$base/v1")
            val failure = java.util.concurrent.atomic.AtomicReference<Throwable?>()
            val done = CountDownLatch(1)
            val scope = CoroutineScope(Dispatchers.Default)
            scope.launch {
                try {
                    provider.complete(cfg, "", listOf(AiChatMessage(AiChatMessage.Role.USER, "hi")), jsonMode = false)
                } catch (t: Throwable) {
                    failure.set(t)
                } finally {
                    done.countDown()
                }
            }
            Thread.sleep(400) // request is now blocked waiting for the response
            EmergencyStopController.triggerEmergencyStop("stuck request", "Test")
            val finished = done.await(3, TimeUnit.SECONDS)
            release.countDown()
            scope.coroutineContext[Job]?.cancel()
            assertTrue("the stuck request must be torn down by the Emergency Stop", finished)
            assertTrue(failure.get() is AiProviderException)
        }
    }

    @Test fun `cancelling the calling coroutine returns promptly even when the server is stuck (Gemini)`() {
        val release = CountDownLatch(1)
        withServer({ release.await(20, TimeUnit.SECONDS) }) { base ->
            val provider = GeminiProvider(OkHttpClient())
            val cfg = ProviderConfig(AiProviderType.GEMINI, baseUrl = "$base/v1beta")
            val scope = CoroutineScope(Dispatchers.Default)
            val job = scope.launch {
                provider.complete(cfg, "k", listOf(AiChatMessage(AiChatMessage.Role.USER, "hi")), jsonMode = false)
            }
            Thread.sleep(400)
            job.cancel()
            val returned = runBlocking { kotlinx.coroutines.withTimeoutOrNull(3_000) { job.join(); true } }
            release.countDown()
            scope.coroutineContext[Job]?.cancel()
            assertEquals("a cancelled caller must not stay blocked until the server answers", true, returned)
        }
    }

    @Test fun `user abort while an HTTP request is in flight is recorded as STOPPED, not as a network failure`() {
        val release = CountDownLatch(1)
        withServer({ release.await(20, TimeUnit.SECONDS) }) { base ->
            val r = newRig()
            val provider = OpenAiCompatibleProvider(AiProviderType.OPENAI_COMPATIBLE, OkHttpClient())
            val cfg = ProviderConfig(AiProviderType.OPENAI_COMPATIBLE, baseUrl = "$base/v1")
            r.planner.thenSuspend {
                provider.complete(cfg, "", listOf(AiChatMessage(AiChatMessage.Role.USER, "plan")), jsonMode = true)
                error("unreachable: the server never answers")
            }
            r.startLive()
            assertTrue(awaitUntil { r.planner.planCount.get() == 1 })
            Thread.sleep(300) // the HTTP request is now blocked in the provider
            r.orch.stopGenerationOnly()
            assertTrue("job must end promptly, not wait for the server", r.awaitFinished(3_000))
            release.countDown()
            assertEquals("STOPPED", r.status())
            assertTrue(r.actions.executed.isEmpty())
            assertTrue("no 'network error' message for a user abort", r.dao.chat.value.none { it.content.contains("network error", ignoreCase = true) })
        }
    }

    @Test fun `emergency stop with an HTTP request in flight ends EMERGENCY_STOPPED and executes nothing`() {
        val release = CountDownLatch(1)
        withServer({ release.await(20, TimeUnit.SECONDS) }) { base ->
            val r = newRig()
            val provider = OpenAiCompatibleProvider(AiProviderType.OPENAI_COMPATIBLE, OkHttpClient())
            val cfg = ProviderConfig(AiProviderType.OPENAI_COMPATIBLE, baseUrl = "$base/v1")
            r.planner.thenSuspend {
                provider.complete(cfg, "", listOf(AiChatMessage(AiChatMessage.Role.USER, "plan")), jsonMode = true)
                error("unreachable")
            }
            r.startLive()
            assertTrue(awaitUntil { r.planner.planCount.get() == 1 })
            Thread.sleep(300)
            EmergencyStopController.triggerEmergencyStop("stuck http", "Test")
            assertTrue(r.awaitFinished(3_000))
            release.countDown()
            assertEquals("EMERGENCY_STOPPED", r.status())
            assertTrue(r.actions.executed.isEmpty())
        }
    }

    @Test fun `a request after the stop is refused before touching the network`() {
        var hit = false
        withServer({ ex -> hit = true; ex.respondJson(200, "{}") }) { base ->
            EmergencyStopController.triggerEmergencyStop("t", "Test")
            val provider = OpenAiCompatibleProvider(AiProviderType.OPENAI_COMPATIBLE, OkHttpClient())
            val cfg = ProviderConfig(AiProviderType.OPENAI_COMPATIBLE, baseUrl = "$base/v1")
            try {
                runBlocking { provider.complete(cfg, "", listOf(AiChatMessage(AiChatMessage.Role.USER, "hi")), false) }
                throw AssertionError("expected AiProviderException")
            } catch (e: AiProviderException) {
                assertTrue(e.message!!.contains("Emergency Stop"))
            }
            assertFalse("no request may reach the server after the stop", hit)
        }
    }
}
