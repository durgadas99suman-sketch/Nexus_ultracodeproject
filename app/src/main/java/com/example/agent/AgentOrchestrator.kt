package com.example.agent

import com.example.ai.AiChatMessage
import com.example.ai.AiProviderException
import com.example.ai.AiProviderRegistry
import com.example.ai.AiStreamEvent
import com.example.ai.ProviderConfig
import com.example.control.ScreenObservation
import com.example.data.AgentTaskEntity
import com.example.data.ChatMessageEntity
import com.example.data.NexusMemoryRepository
import com.example.data.TaskStepEntity
import com.example.security.EmergencyStopController
import com.example.security.PrivacyRedactor
import com.example.security.launchStoppable
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

enum class AgentPhase(val label: String) {
    IDLE("IDLE"),
    OBSERVING("OBSERVING"),
    PLANNING("PLANNING"),
    ACTING("ACTING"),
    VERIFYING("VERIFYING"),
    RECOVERING("RECOVERING"),
    PAUSED("PAUSED"),
    AWAITING_CONFIRMATION("CONFIRMATION GATE"),
    EMERGENCY_STOPPED("E-STOPPED")
}

data class PendingConfirmationRequest(
    val category: SensitiveCategory,
    val actionSummary: String,
    val targetLabel: String,
    val toolCall: AgentToolCall
)

data class AgentRuntimeState(
    val phase: AgentPhase = AgentPhase.IDLE,
    val isRunning: Boolean = false,
    val isPaused: Boolean = false,
    val activeTaskId: Long? = null,
    val activeGoal: String? = null,
    val latestObservation: ScreenObservation? = null,
    val streamingMessage: String = "",
    val pendingConfirmation: PendingConfirmationRequest? = null,
    val statusBanner: String = "Ready. Configure an AI provider or run Demo Mode."
)

/** Tunables of the agent loop (defaults are the production values; tests shrink the delays). */
data class AgentLoopSettings(
    /** Hard cap on Observe->Plan->Act iterations per task. (Original code: 12, which silently ended longer tasks.) */
    val maxIterations: Int = 20,
    /** An unanswered confirmation prompt auto-denies after this long (a stale approval is a safety risk). */
    val confirmationTimeoutMs: Long = 180_000L,
    /** A single planning request may not take longer than this (OkHttp read timeouts only cover inactivity). */
    val planningTimeoutMs: Long = 150_000L,
    /** Wait after an action before re-observing for verification. */
    val settleDelayMs: Long = 220L,
    /** Consecutive "the screen changed under the plan" drops before giving up. */
    val maxStaleStreak: Int = 3,
    /** Consecutive actions that ran but produced no visible change before giving up. */
    val maxUnverifiedStreak: Int = 3,
    /** Consecutive invalid model replies tolerated (each is fed back to the model). */
    val maxInvalidPlanStreak: Int = 3
)

/**
 * Coordinates the Observe -> Plan -> Act -> Verify -> Recover agent execution loop.
 * Honors local EmergencyStopController overrides immediately at every step.
 *
 * Audit notes (all covered by AgentOrchestratorLoopTest / EmergencyStopRegressionTest):
 *  - Jobs are started through [launchStoppable] so they are registered with the Emergency Stop BEFORE running.
 *  - Final bookkeeping runs in NonCancellable: previously the `finally` block's DB writes threw CancellationException
 *    on a cancelled coroutine, so an Emergency Stop left the task row as RUNNING forever and the state/service teardown
 *    in that block never ran.
 *  - The screen is re-observed right before acting; the planned target must still exist (StaleActionGuard) and the
 *    action is re-validated against the FRESH screen (a permission dialog that appeared while the model was thinking
 *    is now caught). The same applies after waiting for a confirmation.
 *  - Recovery actions go through ActionValidator like every other action.
 *  - Blocked / failed / unverified outcomes are fed back to the model; the loop ends honestly (step limit, stuck, stale).
 *  - Only one automation task (and no chat stream during it) can run at a time.
 */
class AgentOrchestrator(
    private val scope: CoroutineScope,
    private val repository: NexusMemoryRepository,
    private val providerRegistry: AiProviderRegistry,
    private val visionEngine: VisionEngine,
    private val planningEngine: PlanningEngine,
    private val actionEngine: ActionEngine,
    private val verificationEngine: VerificationEngine,
    private val recoveryEngine: RecoveryEngine,
    private val memoryEngine: MemoryEngine,
    private val demoEngine: DemoScenarioEngine,
    private val onAutomationStateChanged: (running: Boolean, summary: String) -> Unit = { _, _ -> },
    private val loopSettings: AgentLoopSettings = AgentLoopSettings()
) {
    private val _runtimeState = MutableStateFlow(AgentRuntimeState())
    val runtimeState: StateFlow<AgentRuntimeState> = _runtimeState.asStateFlow()

    private val automationActive = AtomicBoolean(false)
    @Volatile private var automationJob: Job? = null
    @Volatile private var chatJob: Job? = null
    @Volatile private var confirmationDeferred: CompletableDeferred<Boolean>? = null

    private val stopListener: () -> Unit = {
        confirmationDeferred?.complete(false)
        automationJob?.cancel()
        chatJob?.cancel()
        setState {
            it.copy(
                phase = AgentPhase.EMERGENCY_STOPPED,
                isRunning = false,
                isPaused = false,
                pendingConfirmation = null,
                statusBanner = "EMERGENCY STOP ACTIVE — Automation halted until manually reset."
            )
        }
        safeNotify(false, "Emergency Stop active")
    }

    private val resetListener: () -> Unit = {
        _runtimeState.update { cur ->
            if (cur.isRunning) cur else cur.copy(
                phase = AgentPhase.IDLE,
                isPaused = false,
                pendingConfirmation = null,
                statusBanner = "Emergency Stop reset. Ready."
            )
        }
    }

    init {
        EmergencyStopController.addStopListener(stopListener)
        EmergencyStopController.addResetListener(resetListener)
    }

    /** Detaches from the global controller (tests; the app-scoped orchestrator lives for the whole process). */
    fun dispose() {
        EmergencyStopController.removeStopListener(stopListener)
        EmergencyStopController.removeResetListener(resetListener)
    }

    /** Atomic state update; while the Emergency Stop latch is set no write can show "running". */
    private inline fun setState(crossinline transform: (AgentRuntimeState) -> AgentRuntimeState) {
        _runtimeState.update { cur ->
            val next = transform(cur)
            if (EmergencyStopController.isStopped) {
                next.copy(
                    phase = AgentPhase.EMERGENCY_STOPPED,
                    isRunning = false,
                    isPaused = false,
                    pendingConfirmation = null
                )
            } else {
                next
            }
        }
    }

    private fun safeNotify(running: Boolean, summary: String) {
        runCatching { onAutomationStateChanged(running, summary) }
    }

    // ------------------------------------------------------------------------------------------------------------
    // Chat
    // ------------------------------------------------------------------------------------------------------------

    fun startConversationChat(
        prompt: String,
        config: ProviderConfig,
        apiKey: String,
        demoMode: Boolean
    ) {
        if (EmergencyStopController.isStopped) {
            scope.launch {
                runCatching {
                    repository.addChatMessage(
                        ChatMessageEntity(
                            role = "ASSISTANT",
                            content = "Emergency Stop is active. Reset the Emergency Stop controller before sending prompts.",
                            isError = true
                        )
                    )
                }
            }
            return
        }
        if (automationActive.get()) {
            scope.launch {
                runCatching {
                    repository.addChatMessage(
                        ChatMessageEntity(
                            role = "ASSISTANT",
                            content = "An automation task is running. Stop it (or wait for it to finish) before sending chat messages.",
                            isError = true
                        )
                    )
                }
            }
            return
        }

        val previous = chatJob
        previous?.cancel()
        chatJob = scope.launchStoppable(Dispatchers.IO) {
            previous?.join() // let the superseded stream finish its own cleanup first
            runChat(prompt, config, apiKey, demoMode)
        }
    }

    private suspend fun runChat(prompt: String, config: ProviderConfig, apiKey: String, demoMode: Boolean) {
        var assistantId: Long? = null
        val buffer = StringBuilder()
        var finalError: String? = null
        var finalText: String? = null
        try {
            val history = if (demoMode) emptyList() else ChatHistoryBuilder.build(
                repository.recentChatForContext(ChatHistoryBuilder.MAX_MESSAGES + 2)
            )
            repository.addChatMessage(ChatMessageEntity(role = "USER", content = prompt))
            assistantId = repository.addChatMessage(
                ChatMessageEntity(
                    role = "ASSISTANT",
                    content = "",
                    providerName = if (demoMode) "Demo Mode" else config.provider.displayName,
                    modelName = if (demoMode) "Prism3D Dry-Run" else config.model
                )
            )
            setState { it.copy(phase = AgentPhase.PLANNING, isRunning = true, streamingMessage = "") }

            if (demoMode) {
                val demoReply = buildString {
                    appendLine("Demo Mode Ready — Action Plan for \"$prompt\":")
                    appendLine("1. Observe device workspace via Vision Engine (Accessibility + Screen frame).")
                    appendLine("2. Launch Prism3D Mobile Engine using Android Intent APIs.")
                    appendLine("3. Initialize 3D Horror preset, Stalker AI prefab & volumetric fog.")
                    appendLine("4. Handle unexpected modal via Recovery Engine.")
                    appendLine("5. Pause at Blocking Safety Gate before publishing playable build.")
                    appendLine("\nTap 'Run Automation' in Chat or Control Center to watch the live dry-run execute.")
                }
                val sb = StringBuilder()
                for (word in demoReply.split(" ")) {
                    EmergencyStopController.throwIfStopped()
                    sb.append(word).append(' ')
                    val text = sb.toString()
                    setState { it.copy(streamingMessage = text) }
                    repository.updateChatMessage(assistantId, text, "structured_plan_ready", false)
                    delay(28L)
                }
                finalText = sb.toString()
            } else {
                val provider = providerRegistry.get(config.provider)
                val messages = buildList {
                    add(
                        AiChatMessage(
                            AiChatMessage.Role.SYSTEM,
                            "You are NEXUS ULTRA CODE, a helpful Android AI operator assistant. Explain how you will accomplish tasks cleanly and concisely."
                        )
                    )
                    addAll(history)
                    add(AiChatMessage(AiChatMessage.Role.USER, prompt))
                }
                var lastDbWrite = 0L
                provider.streamChat(config, apiKey, messages).collect { event ->
                    when (event) {
                        is AiStreamEvent.Delta -> {
                            buffer.append(event.chunk)
                            val snapshot = buffer.toString()
                            setState { it.copy(streamingMessage = snapshot) }
                            // Throttled: one Room write per token made the chat list recompose hundreds of times per reply.
                            val now = System.currentTimeMillis()
                            if (now - lastDbWrite >= CHAT_DB_WRITE_INTERVAL_MS) {
                                lastDbWrite = now
                                repository.updateChatMessage(assistantId, snapshot, null, false)
                            }
                        }
                        is AiStreamEvent.Completed -> finalText = event.fullText.ifBlank { buffer.toString() }
                        is AiStreamEvent.Error -> finalError = event.message
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            finalError = describe(e)
        } finally {
            withContext(NonCancellable) {
                val stopped = EmergencyStopController.isStopped
                val partial = (finalText ?: buffer.toString())
                runCatching {
                    assistantId?.let { id ->
                        when {
                            finalError != null -> repository.updateChatMessage(
                                id,
                                if (partial.isBlank()) finalError else partial + "\n\n⚠ " + finalError,
                                null,
                                true
                            )
                            stopped && partial.isBlank() -> repository.updateChatMessage(id, "(stopped by Emergency Stop)", null, true)
                            else -> repository.updateChatMessage(id, partial, if (demoMode) "structured_plan_ready" else null, false)
                        }
                    }
                }
                setState {
                    it.copy(
                        phase = if (stopped) AgentPhase.EMERGENCY_STOPPED else AgentPhase.IDLE,
                        isRunning = false,
                        streamingMessage = "",
                        statusBanner = finalError ?: "Response completed."
                    )
                }
            }
        }
    }

    // ------------------------------------------------------------------------------------------------------------
    // Automation
    // ------------------------------------------------------------------------------------------------------------

    private class RunContext(
        val taskId: Long,
        val assistantMsgId: Long,
        val goal: String,
        val config: ProviderConfig,
        val apiKey: String,
        val demoMode: Boolean,
        val includeScreenshots: Boolean,
        val redactSensitive: Boolean,
        val confirmSensitive: Boolean,
        val memoryEnabled: Boolean,
        val transcript: StringBuilder
    )

    private data class LoopOutcome(
        /** Final AgentTaskEntity.status: COMPLETED, PAUSED, FAILED. */
        val status: String,
        val banner: String,
        val chatSummary: String?,
        val chatIsError: Boolean = false
    )

    fun startAutomationTask(
        goal: String,
        config: ProviderConfig,
        apiKey: String,
        demoMode: Boolean,
        includeScreenshots: Boolean,
        redactSensitive: Boolean,
        confirmSensitiveActions: Boolean,
        memoryEnabled: Boolean
    ) {
        if (EmergencyStopController.isStopped) {
            setState {
                it.copy(
                    phase = AgentPhase.EMERGENCY_STOPPED,
                    statusBanner = "Cannot start automation while Emergency Stop is locked."
                )
            }
            return
        }
        if (chatJob?.isActive == true) {
            setState { it.copy(statusBanner = "Wait for the chat reply to finish (or stop it) before starting automation.") }
            return
        }
        if (!automationActive.compareAndSet(false, true)) {
            setState { it.copy(statusBanner = "An automation task is already running (or still shutting down).") }
            return
        }

        val job = scope.launchStoppable(Dispatchers.IO) {
            runAutomation(goal, config, apiKey, demoMode, includeScreenshots, redactSensitive, confirmSensitiveActions, memoryEnabled)
        }
        automationJob = job
        // Sole release point: also runs if the job was cancelled before it ever started.
        job.invokeOnCompletion { automationActive.set(false) }
    }

    private suspend fun runAutomation(
        goal: String,
        config: ProviderConfig,
        apiKey: String,
        demoMode: Boolean,
        includeScreenshots: Boolean,
        redactSensitive: Boolean,
        confirmSensitiveActions: Boolean,
        memoryEnabled: Boolean
    ) {
        var taskId: Long? = null
        var assistantMsgId: Long? = null
        val transcript = StringBuilder()
        var finalStatus = "FAILED"
        var finalBanner = "Automation session finished."
        var finalChatSummary: String? = null
        var finalChatIsError = false
        try {
            if (demoMode) {
                demoEngine.reset(goal)
            }
            val newTaskId = repository.createTask(
                AgentTaskEntity(
                    goalPrompt = goal,
                    status = "RUNNING",
                    isDemoRun = demoMode,
                    providerName = if (demoMode) "Demo Mode" else config.provider.displayName,
                    modelName = if (demoMode) "Prism3D Dry-Run" else config.model
                )
            )
            taskId = newTaskId
            repository.addChatMessage(ChatMessageEntity(role = "USER", content = "[AUTOMATION] $goal"))
            val newAssistantId = repository.addChatMessage(
                ChatMessageEntity(
                    role = "ASSISTANT",
                    content = "Initializing Observe → Plan → Act → Verify loop...",
                    providerName = if (demoMode) "Demo Mode" else config.provider.displayName,
                    modelName = if (demoMode) "Prism3D Dry-Run" else config.model
                )
            )
            assistantMsgId = newAssistantId

            safeNotify(true, goal)
            setState {
                AgentRuntimeState(
                    phase = AgentPhase.OBSERVING,
                    isRunning = true,
                    activeTaskId = newTaskId,
                    activeGoal = goal,
                    statusBanner = "Automation active: $goal"
                )
            }

            val outcome = runLoop(
                RunContext(
                    taskId = newTaskId,
                    assistantMsgId = newAssistantId,
                    goal = goal,
                    config = config,
                    apiKey = apiKey,
                    demoMode = demoMode,
                    includeScreenshots = includeScreenshots,
                    redactSensitive = redactSensitive,
                    confirmSensitive = confirmSensitiveActions,
                    memoryEnabled = memoryEnabled,
                    transcript = transcript
                )
            )
            finalStatus = outcome.status
            finalBanner = outcome.banner
            finalChatSummary = outcome.chatSummary
            finalChatIsError = outcome.chatIsError
        } catch (e: CancellationException) {
            finalStatus = if (EmergencyStopController.isStopped) "EMERGENCY_STOPPED" else "STOPPED"
            transcript.appendLine(
                if (EmergencyStopController.isStopped) "⏹ Halted by Emergency Stop." else "⏹ Task stopped by user."
            )
            finalBanner = if (EmergencyStopController.isStopped) "EMERGENCY STOP ACTIVE — Reset required." else "Task stopped."
            finalChatSummary = finalStatus
            throw e
        } catch (e: Exception) {
            val msg = describe(e)
            finalStatus = "FAILED"
            transcript.appendLine("✖ Error: $msg")
            finalBanner = msg
            finalChatSummary = "ERROR"
            finalChatIsError = true
        } finally {
            withContext(NonCancellable) {
                finalizeRun(taskId, assistantMsgId, transcript, finalStatus, finalBanner, finalChatSummary, finalChatIsError)
            }
        }
    }

    /** Runs even when the coroutine was cancelled (Emergency Stop / user abort); never throws. */
    private suspend fun finalizeRun(
        taskId: Long?,
        assistantMsgId: Long?,
        transcript: StringBuilder,
        status: String,
        banner: String,
        chatSummary: String?,
        chatIsError: Boolean
    ) {
        val stopped = EmergencyStopController.isStopped
        val resolvedStatus = if (stopped) "EMERGENCY_STOPPED" else status
        runCatching { taskId?.let { repository.updateTaskStatus(it, resolvedStatus) } }
        if (stopped) {
            runCatching {
                memoryEngine.log(taskId, "E_STOP", "emergency_stop", "controller", "CANCELLED", "Halted by Emergency Stop")
            }
        } else if (resolvedStatus == "STOPPED") {
            runCatching {
                memoryEngine.log(taskId, "E_STOP", "user_stop", "controller", "CANCELLED", "Stopped by user")
            }
        }
        runCatching {
            assistantMsgId?.let {
                repository.updateChatMessage(it, transcript.toString().trim(), chatSummary, chatIsError)
            }
        }
        setState {
            it.copy(
                phase = if (stopped) AgentPhase.EMERGENCY_STOPPED else AgentPhase.IDLE,
                isRunning = false,
                isPaused = false,
                pendingConfirmation = null,
                statusBanner = if (stopped) "EMERGENCY STOP ACTIVE — Reset required." else banner
            )
        }
        safeNotify(false, "Idle")
    }

    private suspend fun runLoop(ctx: RunContext): LoopOutcome {
        val recentHistory = mutableListOf<String>()
        var consecutiveFailures = 0
        var unverifiedStreak = 0
        var staleStreak = 0
        var invalidPlanStreak = 0
        var planSeeded = false
        val transcript = ctx.transcript

        /** Records a safety block, tells the model, and ends the task (PAUSED) after 3 in a row. Returns the outcome if the loop must end. */
        suspend fun onBlocked(call: AgentToolCall, obs: ScreenObservation, reason: String): LoopOutcome? {
            consecutiveFailures++
            memoryEngine.log(ctx.taskId, "SAFETY", call.toolName, obs.packageName, "BLOCKED", reason)
            transcript.appendLine("⚠ Safety Guardrail blocked action: $reason")
            repository.updateChatMessage(ctx.assistantMsgId, transcript.toString().trim(), "BLOCKED", true)
            recentHistory.add("${describeCall(call, obs)} BLOCKED by safety guardrail: $reason Choose a different safe action or request_user_help.")
            if (consecutiveFailures >= 3) {
                repository.updateTaskStatus(ctx.taskId, "PAUSED")
                return LoopOutcome(
                    "PAUSED",
                    "Paused: repeated actions were blocked by the safety guardrails. Manual takeover recommended.",
                    "BLOCKED",
                    true
                )
            }
            return null
        }

        for (stepIdx in 0 until loopSettings.maxIterations) {
            EmergencyStopController.throwIfStopped()
            waitIfPaused(ctx.taskId)

            // 1. OBSERVE
            setState {
                it.copy(
                    phase = AgentPhase.OBSERVING,
                    statusBanner = "Observing screen (iteration ${stepIdx + 1})..."
                )
            }
            val observation = observe(ctx)
            setState { it.copy(latestObservation = observation) }
            memoryEngine.log(
                taskId = ctx.taskId,
                phase = "VISION",
                toolName = "observe_screen",
                target = observation.packageName,
                outcome = if (observation.isProtectedBlocked) "BLOCKED" else "SUCCESS",
                details = "${observation.activityHint} (${observation.nodes.size} nodes)"
            )
            if (!ctx.demoMode && observation.accessibilityUnavailable) {
                val msg = "The NEXUS Accessibility Service is not connected. Enable it in Android Settings → Accessibility, then start the task again."
                transcript.appendLine("✖ $msg")
                return LoopOutcome("FAILED", msg, "ACCESSIBILITY_UNAVAILABLE", true)
            }

            // 2. PLAN
            setState {
                it.copy(phase = AgentPhase.PLANNING, statusBanner = "Planning next structured tool call...")
            }
            val hints = if (ctx.memoryEnabled) memoryEngine.getPackageHints(observation.packageName) else emptyList()
            val plan = try {
                withTimeoutOrNull(loopSettings.planningTimeoutMs) {
                    planningEngine.planNext(
                        goal = ctx.goal,
                        observation = observation,
                        learnedHints = hints,
                        recentHistory = recentHistory,
                        config = ctx.config,
                        apiKey = ctx.apiKey,
                        demoMode = ctx.demoMode
                    )
                } ?: throw AiProviderException(
                    "The AI provider did not answer within ${loopSettings.planningTimeoutMs / 1000} seconds."
                )
            } catch (e: PlanParseException) {
                invalidPlanStreak++
                val detail = describe(e)
                memoryEngine.log(ctx.taskId, "PLAN", "invalid_model_output", observation.packageName, "FAILED", detail)
                transcript.appendLine("⚠ The model's reply was not a usable action ($detail).")
                recentHistory.add("INVALID MODEL OUTPUT ($detail) — reply with exactly ONE JSON object using one of the listed tools")
                repository.updateChatMessage(ctx.assistantMsgId, transcript.toString().trim(), "INVALID_MODEL_OUTPUT", true)
                if (invalidPlanStreak >= loopSettings.maxInvalidPlanStreak) {
                    return LoopOutcome(
                        "FAILED",
                        "The AI model repeatedly returned replies that could not be used as actions. Try another model.",
                        "INVALID_MODEL_OUTPUT",
                        true
                    )
                }
                continue
            }
            invalidPlanStreak = 0

            if (!planSeeded && plan.plannedSteps.isNotEmpty()) {
                planSeeded = true
                plan.plannedSteps.forEachIndexed { idx, s ->
                    repository.addStep(
                        TaskStepEntity(
                            taskId = ctx.taskId,
                            stepIndex = idx,
                            title = s.title,
                            toolName = s.toolHint,
                            detail = s.detail,
                            status = "PLANNED"
                        )
                    )
                }
            }

            transcript.appendLine("• ${plan.assistantThought}")
            repository.updateChatMessage(
                ctx.assistantMsgId,
                transcript.toString().trim(),
                "${plan.nextToolCall.toolName}: ${plan.nextToolCall.rationale}",
                false
            )

            var call: AgentToolCall = plan.nextToolCall
            val isTerminal = call is AgentToolCall.CompleteTask || call is AgentToolCall.RequestUserHelp

            // 3. FRESHNESS GUARD — re-read the screen the action will really hit.
            var actObs = observation
            if (!isTerminal) {
                EmergencyStopController.throwIfStopped()
                actObs = observe(ctx)
                when (val verdict = StaleActionGuard.check(call, observation, actObs)) {
                    is StaleActionGuard.Verdict.Fresh -> call = verdict.call
                    is StaleActionGuard.Verdict.UnknownTarget -> {
                        onBlocked(call, observation, "Target node '${(call as? AgentToolCall.TapNode)?.nodeId ?: (call as? AgentToolCall.TypeText)?.nodeId}' is not present on the current screen.")
                            ?.let { return it }
                        continue
                    }
                    is StaleActionGuard.Verdict.Stale -> {
                        staleStreak++
                        memoryEngine.log(ctx.taskId, "SAFETY", call.toolName, observation.packageName, "BLOCKED", "Stale plan: ${verdict.reason}")
                        transcript.appendLine("↻ Screen changed while planning (${verdict.reason}); re-planning.")
                        recentHistory.add("${describeCall(call, observation)} DROPPED, not executed: the screen changed while you were planning (${verdict.reason}). Look at the new screen.")
                        if (staleStreak >= loopSettings.maxStaleStreak) {
                            return LoopOutcome(
                                "FAILED",
                                "The screen kept changing before an action could be executed safely. Stopped without acting.",
                                "STALE_SCREEN",
                                true
                            )
                        }
                        continue
                    }
                }
            }
            staleStreak = 0

            // 4. VALIDATE + SAFETY GATE (against the fresh screen)
            val validation = ActionValidator.validate(
                toolCall = call,
                observation = actObs,
                confirmSensitiveActions = ctx.confirmSensitive
            )
            when (validation) {
                is ValidationResult.Allowed -> Unit
                is ValidationResult.Blocked -> {
                    onBlocked(call, actObs, validation.reason)?.let { return it }
                    continue
                }
                is ValidationResult.RequiresConfirmation -> {
                    val approved = askConfirmation(ctx, validation, call)
                    if (!approved) {
                        return LoopOutcome(
                            "PAUSED",
                            "Sensitive action was not approved. Automation paused.",
                            "USER_DENIED",
                            false
                        )
                    }
                    // The user may have taken minutes; make sure the approved target is still what is on screen.
                    EmergencyStopController.throwIfStopped()
                    val afterApproval = observe(ctx)
                    when (val v2 = StaleActionGuard.check(call, actObs, afterApproval)) {
                        is StaleActionGuard.Verdict.UnknownTarget -> {
                            onBlocked(call, actObs, v2.reason)?.let { return it }
                            continue
                        }
                        is StaleActionGuard.Verdict.Stale -> {
                            staleStreak++
                            memoryEngine.log(ctx.taskId, "SAFETY", call.toolName, actObs.packageName, "BLOCKED", "Approved action dropped: ${v2.reason}")
                            transcript.appendLine("↻ Approved action dropped because the screen changed (${v2.reason}).")
                            recentHistory.add("${describeCall(call, actObs)} was approved but DROPPED because the screen changed (${v2.reason}). Look at the new screen.")
                            if (staleStreak >= loopSettings.maxStaleStreak) {
                                return LoopOutcome("FAILED", "The screen kept changing. Stopped without acting.", "STALE_SCREEN", true)
                            }
                            continue
                        }
                        is StaleActionGuard.Verdict.Fresh -> {
                            call = v2.call
                            actObs = afterApproval
                        }
                    }
                    val recheck = ActionValidator.validate(call, actObs, confirmSensitiveActions = ctx.confirmSensitive)
                    if (recheck is ValidationResult.Blocked) {
                        onBlocked(call, actObs, recheck.reason)?.let { return it }
                        continue
                    }
                }
            }

            // Terminal tools
            if (call is AgentToolCall.CompleteTask) {
                val stepId = repository.addStep(
                    TaskStepEntity(
                        taskId = ctx.taskId,
                        stepIndex = stepIdx + 10,
                        title = "Task Complete",
                        toolName = "complete_task",
                        detail = call.summary,
                        status = "COMPLETED",
                        verificationNote = COMPLETION_NOTE
                    )
                )
                repository.updateStepStatus(stepId, "COMPLETED", COMPLETION_NOTE)
                memoryEngine.log(ctx.taskId, "VERIFY", "complete_task", actObs.packageName, "SUCCESS", call.summary)
                transcript.appendLine("✔ ${call.summary}")
                return LoopOutcome("COMPLETED", "Task completed (reported by the model; verify the result yourself).", "complete_task")
            }
            if (call is AgentToolCall.RequestUserHelp) {
                memoryEngine.log(ctx.taskId, "RECOVERY", "request_user_help", actObs.packageName, "BLOCKED", call.reason)
                transcript.appendLine("⏸ Manual Takeover Requested: ${call.reason}")
                return LoopOutcome("PAUSED", "Manual takeover requested: ${call.reason}", "request_user_help")
            }

            // The user may have paused while the model was thinking / the screen may have been used manually.
            if (waitIfPaused(ctx.taskId)) {
                recentHistory.add("${describeCall(call, actObs)} DROPPED: the user paused and may have changed the screen. Re-read the screen.")
                continue
            }
            EmergencyStopController.throwIfStopped()

            // 5. ACT
            setState {
                it.copy(
                    phase = AgentPhase.ACTING,
                    statusBanner = "Executing ${call.toolName}: ${call.rationale}"
                )
            }
            val stepRowId = repository.addStep(
                TaskStepEntity(
                    taskId = ctx.taskId,
                    stepIndex = stepIdx,
                    title = call.rationale.take(48),
                    toolName = call.toolName,
                    detail = call.rationale,
                    status = "IN_PROGRESS"
                )
            )
            val execResult = actionEngine.execute(call, actObs, ctx.demoMode)

            // 6. VERIFY
            setState { it.copy(phase = AgentPhase.VERIFYING, statusBanner = "Verifying action outcome...") }
            delay(loopSettings.settleDelayMs)
            val afterObs = observe(ctx)
            setState { it.copy(latestObservation = afterObs) }
            val verification = verificationEngine.verify(actObs, afterObs, call, execResult)
            val label = describeCall(call, actObs)

            if (verification.verified) {
                consecutiveFailures = 0
                unverifiedStreak = 0
                recentHistory.add("$label -> ${execResult.summary} (screen updated)")
                repository.updateStepStatus(stepRowId, "COMPLETED", verification.note)
                memoryEngine.log(ctx.taskId, "ACTION", call.toolName, afterObs.packageName, "SUCCESS", execResult.summary)
                if (ctx.memoryEnabled) {
                    memoryEngine.recordSuccessfulPattern(actObs, call)
                }
            } else if (!verification.dispatchFailed) {
                // The action ran, but nothing visibly changed. That is NOT proof of failure (toggles, ripples, async
                // loads) so we do not "recover" by pressing Back; we tell the model and stop if it keeps happening.
                unverifiedStreak++
                recentHistory.add("$label -> ${execResult.summary}, but the screen did NOT visibly change (it may not have worked; try something different)")
                repository.updateStepStatus(stepRowId, "COMPLETED", "Dispatched; no visible change (unverified)")
                memoryEngine.log(ctx.taskId, "VERIFY", call.toolName, afterObs.packageName, "FAILED", verification.note)
                if (unverifiedStreak >= loopSettings.maxUnverifiedStreak) {
                    transcript.appendLine("⚠ No visible progress after $unverifiedStreak actions; stopping for manual takeover.")
                    return LoopOutcome(
                        "FAILED",
                        "No visible progress after $unverifiedStreak consecutive actions. Stopped for manual takeover.",
                        "NO_PROGRESS",
                        true
                    )
                }
            } else {
                consecutiveFailures++
                recentHistory.add("$label FAILED: ${verification.note}")
                repository.updateStepStatus(stepRowId, "FAILED", verification.note)
                memoryEngine.log(ctx.taskId, "VERIFY", call.toolName, afterObs.packageName, "FAILED", verification.note)

                // 7. RECOVER (validated like any other action)
                setState {
                    it.copy(phase = AgentPhase.RECOVERING, statusBanner = "Recovery Engine analyzing failed action...")
                }
                val recoveryTool = recoveryEngine.suggestRecovery(afterObs, verification.note, consecutiveFailures)
                if (recoveryTool == null || recoveryTool is AgentToolCall.RequestUserHelp) {
                    transcript.appendLine("⚠ Recovery paused for manual intervention: ${verification.note}")
                    return LoopOutcome(
                        "FAILED",
                        "Recovery exhausted: ${verification.note}. Manual intervention required.",
                        "RECOVERY_PAUSED",
                        true
                    )
                }
                EmergencyStopController.throwIfStopped()
                when (val recValidation = ActionValidator.validate(recoveryTool, afterObs, confirmSensitiveActions = true)) {
                    is ValidationResult.Allowed -> {
                        val recResult = actionEngine.execute(recoveryTool, afterObs, ctx.demoMode)
                        memoryEngine.log(
                            ctx.taskId, "RECOVERY", recoveryTool.toolName, afterObs.packageName,
                            if (recResult.success) "SUCCESS" else "FAILED", recResult.summary
                        )
                        recentHistory.add("RECOVERY ${recoveryTool.toolName}: ${recResult.summary}")
                        if (recResult.success) {
                            repository.updateStepStatus(stepRowId, "RECOVERED", "Recovered via ${recoveryTool.toolName}")
                        }
                    }
                    is ValidationResult.Blocked -> {
                        memoryEngine.log(ctx.taskId, "SAFETY", recoveryTool.toolName, afterObs.packageName, "BLOCKED", "Recovery not permitted: ${recValidation.reason}")
                        recentHistory.add("RECOVERY ${recoveryTool.toolName} skipped by safety guardrail: ${recValidation.reason}")
                    }
                    is ValidationResult.RequiresConfirmation -> {
                        memoryEngine.log(ctx.taskId, "SAFETY", recoveryTool.toolName, afterObs.packageName, "BLOCKED", "Recovery needs confirmation; skipped")
                        recentHistory.add("RECOVERY ${recoveryTool.toolName} skipped: it would need user confirmation")
                    }
                }
            }
        }

        transcript.appendLine("⚠ Step limit (${loopSettings.maxIterations}) reached before the goal was completed.")
        return LoopOutcome(
            "FAILED",
            "Step limit (${loopSettings.maxIterations}) reached before the goal was completed.",
            "STEP_LIMIT",
            true
        )
    }

    private suspend fun observe(ctx: RunContext): ScreenObservation =
        visionEngine.observe(ctx.demoMode, ctx.includeScreenshots, ctx.redactSensitive)

    private suspend fun askConfirmation(
        ctx: RunContext,
        validation: ValidationResult.RequiresConfirmation,
        call: AgentToolCall
    ): Boolean {
        memoryEngine.log(
            ctx.taskId, "SAFETY", call.toolName, validation.targetLabel, "PAUSED",
            "Awaiting user approval (${validation.category.title})"
        )
        val deferred = CompletableDeferred<Boolean>()
        confirmationDeferred = deferred
        repository.updateTaskStatus(ctx.taskId, "PAUSED")
        setState {
            it.copy(
                phase = AgentPhase.AWAITING_CONFIRMATION,
                isPaused = true,
                pendingConfirmation = PendingConfirmationRequest(
                    category = validation.category,
                    actionSummary = validation.actionSummary,
                    targetLabel = validation.targetLabel,
                    toolCall = call
                ),
                statusBanner = "Paused for confirmation: ${validation.category.title}"
            )
        }
        // Make the persistent notification say so: the user is probably looking at another app.
        safeNotify(true, "Waiting for your approval: ${validation.category.title}")

        val answer = try {
            withTimeoutOrNull(loopSettings.confirmationTimeoutMs) { deferred.await() }
        } finally {
            confirmationDeferred = null
        }
        setState { it.copy(pendingConfirmation = null, isPaused = false) }
        safeNotify(true, ctx.goal)

        val approved = answer == true && !EmergencyStopController.isStopped
        if (approved) {
            repository.updateTaskStatus(ctx.taskId, "RUNNING")
            memoryEngine.log(ctx.taskId, "SAFETY", call.toolName, validation.targetLabel, "CONFIRMED", "Approved by user")
        } else {
            val why = if (answer == null) "No answer within ${loopSettings.confirmationTimeoutMs / 1000}s; denied automatically" else "Denied by user"
            memoryEngine.log(ctx.taskId, "SAFETY", call.toolName, validation.targetLabel, "CANCELLED", why)
            ctx.transcript.appendLine(
                if (answer == null) "✖ Sensitive action not approved in time. Pausing automation."
                else "✖ Sensitive action denied by user. Pausing automation."
            )
            repository.updateChatMessage(ctx.assistantMsgId, ctx.transcript.toString().trim(), "USER_DENIED", false)
            repository.updateTaskStatus(ctx.taskId, "PAUSED")
        }
        return approved
    }

    fun resolveConfirmation(approved: Boolean) {
        confirmationDeferred?.complete(approved)
    }

    fun pauseAutomation() {
        val current = _runtimeState.value
        if (!current.isRunning) return
        setState {
            it.copy(isPaused = true, phase = AgentPhase.PAUSED, statusBanner = "Automation paused by user.")
        }
        current.activeTaskId?.let { id ->
            scope.launch(Dispatchers.IO) { runCatching { repository.updateTaskStatus(id, "PAUSED") } }
        }
    }

    fun resumeAutomation() {
        if (EmergencyStopController.isStopped) return
        val current = _runtimeState.value
        if (!current.isRunning) return
        setState {
            it.copy(isPaused = false, phase = AgentPhase.OBSERVING, statusBanner = "Resuming automation...")
        }
        current.activeTaskId?.let { id ->
            scope.launch(Dispatchers.IO) { runCatching { repository.updateTaskStatus(id, "RUNNING") } }
        }
    }

    /** Soft stop (user pressed "Stop" — not the Emergency Stop). Final bookkeeping happens in the job's NonCancellable finalizer. */
    fun stopGenerationOnly() {
        confirmationDeferred?.complete(false)
        automationJob?.cancel()
        chatJob?.cancel()
        safeNotify(false, "Stopped")
        setState {
            it.copy(
                phase = AgentPhase.IDLE,
                isRunning = false,
                isPaused = false,
                pendingConfirmation = null,
                statusBanner = "Generation / task stopped."
            )
        }
    }

    /** @return true if the loop had to wait because the user paused. */
    private suspend fun waitIfPaused(taskId: Long): Boolean {
        var waited = false
        while (_runtimeState.value.isPaused && !EmergencyStopController.isStopped) {
            waited = true
            delay(200L)
        }
        EmergencyStopController.throwIfStopped()
        if (waited) {
            repository.updateTaskStatus(taskId, "RUNNING")
        }
        return waited
    }

    private fun describeCall(call: AgentToolCall, obs: ScreenObservation): String = when (call) {
        is AgentToolCall.TapNode ->
            "tap_node('${obs.nodes.firstOrNull { it.nodeId == call.nodeId }?.primaryLabel() ?: call.expectedLabel}')"
        is AgentToolCall.TapCoordinates -> "tap_coordinates(${call.x},${call.y})"
        is AgentToolCall.TypeText -> {
            val field = call.nodeId?.let { id -> obs.nodes.firstOrNull { it.nodeId == id }?.primaryLabel() }
            "type_text(${field?.let { "field '$it'" } ?: "focused field"}, ${call.text.length} chars)"
        }
        is AgentToolCall.OpenApp -> "open_app('${call.appNameOrPackage}')"
        is AgentToolCall.Scroll -> "scroll(${call.direction})"
        else -> call.toolName
    }

    /** Short, secret-free message for UI/DB: provider errors must never echo keys or long payloads. */
    private fun describe(e: Throwable): String {
        val raw = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
        return PrivacyRedactor.redactText(raw).replace(Regex("\\s+"), " ").take(300)
    }

    private companion object {
        const val CHAT_DB_WRITE_INTERVAL_MS = 120L
        const val COMPLETION_NOTE = "Completion reported by the model (not independently verified)"
    }
}
