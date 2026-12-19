package com.example

import com.example.agent.AgentPhase
import com.example.agent.AgentToolCall
import com.example.agent.PlanParseException
import com.example.ai.AiChatMessage
import com.example.ai.AiProvider
import com.example.ai.AiProviderRegistry
import com.example.ai.AiProviderType
import com.example.ai.AiStreamEvent
import com.example.ai.ConnectionTestResult
import com.example.ai.ProviderConfig
import com.example.control.ActionExecutionResult
import com.example.control.ScreenObservation
import com.example.security.EmergencyStopController
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * End-to-end tests of the Observe -> Plan -> Act -> Verify -> Recover loop in LIVE (non-demo) mode with scripted
 * device-facing engines. They run on the plain JVM: no emulator, no network.
 */
class AgentOrchestratorLoopTest {

    private lateinit var rig: Rig

    @Before fun setUp() { EmergencyStopController.resetForTesting() }

    @After fun tearDown() {
        if (::rig.isInitialized) rig.close() else EmergencyStopController.resetForTesting()
    }

    private fun newRig(
        settings: com.example.agent.AgentLoopSettings = fastLoop(),
        registry: AiProviderRegistry = AiProviderRegistry(emptyList()),
        realEngines: Boolean = false
    ): Rig {
        rig = Rig(settings, registry, realEngines)
        return rig
    }

    /** finalizeRun() always ends with notify(false, "Idle"): a deterministic "task is completely wrapped up" signal. */
    private fun Rig.awaitFinished(ms: Long = 8_000L): Boolean = awaitUntil(ms) { serviceCalls.any { it == (false to "Idle") } }

    private val tap = AgentToolCall.TapNode("n_0", "Continue", "tap continue")

    // ---------------------------------------------------------------------------------------------------------------
    @Test fun `complete_task ends COMPLETED and does not claim independent verification`() {
        val r = newRig()
        r.planner.then(AgentToolCall.CompleteTask("All done", "finished"))
        r.startLive()
        assertTrue(r.awaitFinished())
        assertEquals("COMPLETED", r.status())
        assertTrue(r.dao.steps.value.any { (it.verificationNote ?: "").contains("not independently verified") })
        assertFalse("must not claim 'Goal verified'", r.banner().contains("Goal verified", ignoreCase = true))
        assertTrue(r.dao.chat.value.any { it.content.contains("✔ All done") })
        // service was started for the run and stopped at the end
        assertTrue(r.serviceCalls.first().first)
        assertEquals(false to "Idle", r.serviceCalls.last())
    }

    @Test fun `reaching the step limit is reported as FAILED not silently finished`() {
        val r = newRig(fastLoop(maxIterations = 4))
        r.vision.current = Obs.screen(Obs.node("n_0", "Continue"), Obs.node("n_1", "Counter 0", clickable = false))
        var counter = 0
        r.actions.onExecute = {
            counter++
            r.vision.current = Obs.screen(Obs.node("n_0", "Continue"), Obs.node("n_1", "Counter $counter", clickable = false))
        }
        r.planner.repeating = tap
        r.startLive()
        assertTrue(r.awaitFinished())
        assertEquals("FAILED", r.status())
        assertTrue(r.banner(), r.banner().contains("Step limit (4)"))
        assertEquals(4, r.actions.executed.size)
        assertTrue(r.dao.chat.value.any { it.isError && it.content.contains("Step limit") })
    }

    @Test fun `unavailable accessibility service fails fast without calling the model`() {
        val r = newRig()
        r.vision.current = ScreenObservation("unavailable", "Accessibility Service not enabled", 1080, 2400, emptyList(), accessibilityUnavailable = true)
        r.startLive()
        assertTrue(r.awaitFinished())
        assertEquals("FAILED", r.status())
        assertEquals(0, r.planner.planCount.get())
        assertTrue(r.banner().contains("Accessibility", ignoreCase = true))
    }

    // ----------------------------------------------- stale-screen guard -------------------------------------------
    @Test fun `a plan made for an older screen is dropped and not executed`() {
        val r = newRig()
        val before = Obs.screen(Obs.node("n_0", "Continue", cy = 800))
        val after = Obs.screen(Obs.node("n_0", "Continue", cy = 1700)) // same button, moved far away
        r.vision.enqueue(before)
        r.vision.current = after
        r.planner.then(tap)
        r.planner.then(AgentToolCall.CompleteTask("done", "done"))
        r.startLive()
        assertTrue(r.awaitFinished())
        assertTrue("stale plan must not be executed", r.actions.executed.isEmpty())
        assertTrue(r.planner.historySeen[1].any { it.contains("DROPPED") })
        assertEquals("COMPLETED", r.status())
    }

    @Test fun `a permission dialog that appears while the model is thinking is never tapped`() {
        val r = newRig()
        val dialog = Obs.screen(Obs.node("n_0", "Allow"), pkg = "com.google.android.permissioncontroller")
        r.planner.thenSuspend { _ ->
            delay(50)
            r.vision.current = dialog // the system dialog pops up during the slow AI round trip
            com.example.agent.AgentPlanResponse("tap", emptyList(), tap)
        }
        r.planner.then(AgentToolCall.RequestUserHelp("a system permission dialog needs you", "hand over"))
        r.startLive()
        assertTrue(r.awaitFinished())
        assertTrue(r.actions.executed.isEmpty())
        assertTrue(r.planner.historySeen[1].any { it.contains("foreground app changed") })
        assertEquals("PAUSED", r.status())
    }

    @Test fun `the fresh screen is validated again (target became disabled)`() {
        val r = newRig()
        r.vision.enqueue(Obs.screen(Obs.node("n_0", "Continue", enabled = true)))
        r.vision.current = Obs.screen(Obs.node("n_0", "Continue", enabled = false))
        r.planner.then(tap)
        r.planner.then(AgentToolCall.CompleteTask("ok", "done"))
        r.startLive()
        assertTrue(r.awaitFinished())
        assertTrue(r.actions.executed.isEmpty())
        assertTrue(r.planner.historySeen[1].any { it.contains("BLOCKED") && it.contains("disabled") })
    }

    // ----------------------------------------------- feedback to the model ----------------------------------------
    @Test fun `a blocked action is reported back to the model`() {
        val r = newRig()
        r.planner.then(AgentToolCall.TapNode("n_404", "Ghost", "tap ghost"))
        r.planner.then(AgentToolCall.CompleteTask("ok", "done"))
        r.startLive()
        assertTrue(r.awaitFinished())
        assertTrue(r.planner.historySeen[1].any { it.contains("BLOCKED by safety guardrail") })
        assertTrue(r.actions.executed.isEmpty())
    }

    @Test fun `three blocked actions in a row pause the task for manual takeover`() {
        val r = newRig()
        r.planner.repeating = AgentToolCall.TapNode("n_404", "Ghost", "tap ghost")
        r.startLive()
        assertTrue(r.awaitFinished())
        assertEquals("PAUSED", r.status())
        assertEquals(3, r.planner.planCount.get())
        assertTrue(r.actions.executed.isEmpty())
    }

    @Test fun `an action that runs but changes nothing is reported and never answered with Back`() {
        val r = newRig()
        r.planner.repeating = tap // screen never changes
        r.startLive()
        assertTrue(r.awaitFinished())
        assertEquals("FAILED", r.status())
        assertTrue(r.banner(), r.banner().contains("No visible progress"))
        assertTrue(r.actions.executed.none { it is AgentToolCall.PressBack })
        assertEquals(3, r.actions.executed.size)
        assertTrue(r.planner.historySeen[1].any { it.contains("did NOT visibly change") })
    }

    @Test fun `invalid model output is retried and fed back, then fails after three tries`() {
        val r = newRig()
        r.planner.thenThrow(PlanParseException("not json"))
        r.planner.thenThrow(PlanParseException("still not json"))
        r.planner.then(AgentToolCall.CompleteTask("ok", "done"))
        r.startLive()
        assertTrue(r.awaitFinished())
        assertEquals("COMPLETED", r.status())
        assertTrue(r.planner.historySeen[1].any { it.contains("INVALID MODEL OUTPUT") })
    }

    @Test fun `repeatedly invalid model output ends the task as FAILED`() {
        val r = newRig()
        repeat(5) { r.planner.thenThrow(PlanParseException("garbage")) }
        r.startLive()
        assertTrue(r.awaitFinished())
        assertEquals("FAILED", r.status())
        assertEquals(3, r.planner.planCount.get())
    }

    @Test fun `provider errors fail the task and never leak secrets into the message`() {
        val r = newRig()
        r.planner.thenThrow(IllegalStateException("upstream said: key AIzaSyDUMMYDUMMYDUMMYDUMMYDUMMY12345 is bad"))
        r.startLive()
        assertTrue(r.awaitFinished())
        assertEquals("FAILED", r.status())
        assertFalse(r.banner().contains("AIza"))
        assertTrue(r.dao.chat.value.none { it.content.contains("AIzaSyDUMMY") })
    }

    @Test fun `a planning request that never answers times out instead of hanging the task`() {
        val r = newRig(fastLoop().copy(planningTimeoutMs = 300L))
        r.planner.thenSuspend { awaitCancellation() }
        r.startLive()
        assertTrue(r.awaitFinished())
        assertEquals("FAILED", r.status())
        assertTrue(r.banner(), r.banner().contains("did not answer"))
    }

    // ----------------------------------------------- confirmation gate ------------------------------------------
    private val deleteTap = AgentToolCall.TapNode("n_0", "Delete draft", "remove the draft")

    private fun sensitiveScreen(label: String = "Delete draft") = Obs.screen(Obs.node("n_0", label))

    @Test fun `a sensitive action runs only after the user approves`() {
        val r = newRig()
        r.vision.current = sensitiveScreen()
        r.planner.then(deleteTap)
        r.planner.then(AgentToolCall.CompleteTask("done", "done"))
        r.startLive()
        assertTrue(awaitUntil { r.orch.runtimeState.value.phase == AgentPhase.AWAITING_CONFIRMATION })
        assertTrue("nothing may execute before approval", r.actions.executed.isEmpty())
        assertNotNull(r.orch.runtimeState.value.pendingConfirmation)
        assertTrue("notification must say we are waiting", r.serviceCalls.any { it.first && it.second.startsWith("Waiting for your approval") })
        r.orch.resolveConfirmation(true)
        assertTrue(r.awaitFinished())
        assertEquals(1, r.actions.executed.size)
        assertEquals("COMPLETED", r.status())
        assertTrue(r.logOutcomes().contains("SAFETY:CONFIRMED"))
    }

    @Test fun `denying a sensitive action pauses the task and executes nothing`() {
        val r = newRig()
        r.vision.current = sensitiveScreen()
        r.planner.then(deleteTap)
        r.startLive()
        assertTrue(awaitUntil { r.orch.runtimeState.value.phase == AgentPhase.AWAITING_CONFIRMATION })
        r.orch.resolveConfirmation(false)
        assertTrue(r.awaitFinished())
        assertEquals("PAUSED", r.status())
        assertTrue(r.actions.executed.isEmpty())
    }

    @Test fun `an unanswered confirmation times out as denied`() {
        val r = newRig(fastLoop(confirmationTimeoutMs = 300L))
        r.vision.current = sensitiveScreen()
        r.planner.then(deleteTap)
        r.startLive()
        assertTrue(r.awaitFinished())
        assertEquals("PAUSED", r.status())
        assertTrue(r.actions.executed.isEmpty())
        assertTrue(r.logOutcomes().contains("SAFETY:CANCELLED"))
    }

    @Test fun `an approval is void if the screen changed while the user was deciding`() {
        val r = newRig()
        r.vision.current = sensitiveScreen()
        r.planner.then(deleteTap)
        r.planner.then(AgentToolCall.CompleteTask("done", "done"))
        r.startLive()
        assertTrue(awaitUntil { r.orch.runtimeState.value.phase == AgentPhase.AWAITING_CONFIRMATION })
        r.vision.current = Obs.screen(Obs.node("n_0", "Something else entirely")) // user switched screen meanwhile
        r.orch.resolveConfirmation(true)
        assertTrue(r.awaitFinished())
        assertTrue("approved-but-stale action must NOT run", r.actions.executed.isEmpty())
        assertTrue(r.planner.historySeen[1].any { it.contains("approved but DROPPED") })
    }

    @Test fun `with confirmations disabled in settings a sensitive tap runs directly`() {
        val r = newRig()
        r.vision.current = sensitiveScreen()
        r.planner.then(deleteTap)
        r.planner.then(AgentToolCall.CompleteTask("done", "done"))
        r.startLive(confirm = false)
        assertTrue(r.awaitFinished())
        assertEquals(1, r.actions.executed.size)
    }

    // ----------------------------------------------- recovery ---------------------------------------------------
    @Test fun `failed dispatch recovers only by tapping an unambiguous dismiss control, after validation`() {
        val r = newRig()
        r.vision.current = Obs.screen(Obs.node("n_0", "Continue"), Obs.node("n_1", "Close", cy = 1200))
        var first = true
        r.actions.result = { call ->
            if (first && call is AgentToolCall.TapNode) { first = false; ActionExecutionResult(false, "gesture cancelled", "gesture cancelled") }
            else ActionExecutionResult(true, "ok")
        }
        r.planner.then(tap)
        r.planner.then(AgentToolCall.CompleteTask("done", "done"))
        r.startLive()
        assertTrue(r.awaitFinished())
        assertEquals(2, r.actions.executed.size)
        assertEquals("n_1", (r.actions.executed[1] as AgentToolCall.TapNode).nodeId)
        assertTrue(r.planner.historySeen[1].any { it.contains("FAILED") })
    }

    @Test fun `recovery never taps a destructive Cancel-style button`() {
        val r = newRig()
        r.vision.current = Obs.screen(Obs.node("n_0", "Continue"), Obs.node("n_1", "Cancel subscription", cy = 1200))
        var first = true
        r.actions.result = { call ->
            if (first && call is AgentToolCall.TapNode) { first = false; ActionExecutionResult(false, "gesture cancelled", "gesture cancelled") }
            else ActionExecutionResult(true, "ok")
        }
        r.planner.then(tap)
        r.planner.then(AgentToolCall.CompleteTask("done", "done"))
        r.startLive()
        assertTrue(r.awaitFinished())
        assertTrue(r.actions.executed.none { it is AgentToolCall.TapNode && it.nodeId == "n_1" })
        assertTrue(r.actions.executed[1] is AgentToolCall.WaitAndObserve)
    }

    @Test fun `three failed dispatches in a row end the task for manual intervention`() {
        val r = newRig()
        r.actions.result = { ActionExecutionResult(false, "nope", "nope") }
        r.planner.repeating = tap
        r.startLive()
        assertTrue(r.awaitFinished())
        assertEquals("FAILED", r.status())
        assertTrue(r.banner(), r.banner().contains("Recovery exhausted"))
    }

    // ----------------------------------------------- concurrency + chat ------------------------------------------
    @Test fun `only one automation task can run and chat is refused while it runs`() {
        val r = newRig()
        r.planner.thenSuspend { awaitCancellation() } // task stays busy
        r.startLive("first")
        assertTrue(awaitUntil { r.orch.runtimeState.value.isRunning && r.planner.planCount.get() == 1 })
        r.startLive("second")
        assertTrue(awaitUntil { r.banner().contains("already running") })
        assertEquals("second task must not be created", 1, r.dao.tasks.value.size)

        r.orch.startConversationChat("hello", ProviderConfig(AiProviderType.GEMINI), "key", demoMode = false)
        assertTrue(awaitUntil { r.dao.chat.value.any { it.isError && it.content.contains("automation task is running") } })

        r.orch.stopGenerationOnly()
        assertTrue(r.awaitFinished())
        assertEquals("STOPPED", r.status())
    }

    private class RecordingProvider(private val reply: String) : AiProvider {
        override val providerType = AiProviderType.GEMINI
        val seen = CopyOnWriteArrayList<List<AiChatMessage>>()
        override suspend fun testConnection(config: ProviderConfig, apiKey: String) = ConnectionTestResult(true, 1, "ok")
        override fun streamChat(config: ProviderConfig, apiKey: String, messages: List<AiChatMessage>): Flow<AiStreamEvent> = flow {
            seen += messages
            emit(AiStreamEvent.Delta(reply))
            emit(AiStreamEvent.Completed(reply))
        }
        override suspend fun complete(config: ProviderConfig, apiKey: String, messages: List<AiChatMessage>, jsonMode: Boolean) = reply
    }

    @Test fun `chat sends earlier turns as context (it used to forget the previous message)`() {
        val provider = RecordingProvider("hi there")
        val r = newRig(registry = AiProviderRegistry(listOf(provider)))
        val cfg = ProviderConfig(AiProviderType.GEMINI)
        r.orch.startConversationChat("hello", cfg, "key", demoMode = false)
        assertTrue(awaitUntil { r.dao.chat.value.any { it.role == "ASSISTANT" && it.content == "hi there" } && !r.orch.runtimeState.value.isRunning })
        r.orch.startConversationChat("what did I say?", cfg, "key", demoMode = false)
        assertTrue(awaitUntil { provider.seen.size == 2 })
        val second = provider.seen[1]
        assertEquals(AiChatMessage.Role.SYSTEM, second.first().role)
        assertEquals(listOf("hello", "hi there", "what did I say?"), second.drop(1).map { it.content })
    }

    @Test fun `a provider that throws inside the stream cannot crash the app scope`() {
        val failing = object : AiProvider {
            override val providerType = AiProviderType.GEMINI
            override suspend fun testConnection(config: ProviderConfig, apiKey: String) = ConnectionTestResult(false, 0, "x")
            override fun streamChat(config: ProviderConfig, apiKey: String, messages: List<AiChatMessage>): Flow<AiStreamEvent> =
                flow { throw IllegalStateException("kaboom") }
            override suspend fun complete(config: ProviderConfig, apiKey: String, messages: List<AiChatMessage>, jsonMode: Boolean) = ""
        }
        val r = newRig(registry = AiProviderRegistry(listOf(failing)))
        r.orch.startConversationChat("hello", ProviderConfig(AiProviderType.GEMINI), "key", demoMode = false)
        assertTrue(awaitUntil { r.dao.chat.value.any { it.role == "ASSISTANT" && it.isError && it.content.contains("kaboom") } })
        assertTrue(awaitUntil { !r.orch.runtimeState.value.isRunning })
    }

    // ----------------------------------------------- startup hygiene ---------------------------------------------
    @Test fun `tasks left RUNNING or PAUSED by a dead process are marked INTERRUPTED and nothing resumes`() {
        val r = newRig()
        kotlinx.coroutines.runBlocking {
            val running = r.repo.createTask(com.example.data.AgentTaskEntity(goalPrompt = "a", status = "RUNNING"))
            val paused = r.repo.createTask(com.example.data.AgentTaskEntity(goalPrompt = "b", status = "PAUSED"))
            val done = r.repo.createTask(com.example.data.AgentTaskEntity(goalPrompt = "c", status = "COMPLETED"))
            assertEquals(2, r.repo.markUnfinishedTasksInterrupted())
            assertEquals("INTERRUPTED", r.dao.taskStatus(running))
            assertEquals("INTERRUPTED", r.dao.taskStatus(paused))
            assertEquals("COMPLETED", r.dao.taskStatus(done))
        }
        Thread.sleep(200)
        assertEquals(0, r.planner.planCount.get())
        assertFalse(r.orch.runtimeState.value.isRunning)
    }

    // ----------------------------------------------- demo mode (default mode of the app) --------------------------
    @Test fun `demo mode still runs end to end through the confirmation gate`() {
        val r = newRig(realEngines = true)
        r.startDemo()
        assertTrue("demo should reach the publish confirmation", awaitUntil(30_000) {
            r.orch.runtimeState.value.phase == AgentPhase.AWAITING_CONFIRMATION
        })
        r.orch.resolveConfirmation(true)
        assertTrue(r.awaitFinished(30_000))
        assertEquals("COMPLETED", r.status())
    }
}
