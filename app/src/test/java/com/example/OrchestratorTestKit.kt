package com.example

import com.example.agent.ActionEngine
import com.example.agent.AgentLoopSettings
import com.example.agent.AgentOrchestrator
import com.example.agent.AgentPlanResponse
import com.example.agent.AgentToolCall
import com.example.agent.DemoScenarioEngine
import com.example.agent.MemoryEngine
import com.example.agent.PlanningEngine
import com.example.agent.RecoveryEngine
import com.example.agent.VerificationEngine
import com.example.agent.VisionEngine
import com.example.ai.AiProvider
import com.example.ai.AiProviderRegistry
import com.example.ai.AiProviderType
import com.example.ai.ProviderConfig
import com.example.control.ActionExecutionResult
import com.example.control.AppLaunching
import com.example.control.ScreenObservation
import com.example.control.UiBounds
import com.example.control.UiNodeInfo
import com.example.data.NexusMemoryRepository
import com.example.security.EmergencyStopController
import com.example.security.InMemoryKeyVault
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob

/** Screen/node builders for tests. */
object Obs {
    const val APP = "com.demo.shop"

    fun node(
        id: String,
        label: String,
        cx: Int = 540,
        cy: Int = 800,
        w: Int = 300,
        h: Int = 120,
        clickable: Boolean = true,
        editable: Boolean = false,
        enabled: Boolean = true,
        redacted: Boolean = false,
        cls: String = "android.widget.Button"
    ) = UiNodeInfo(
        nodeId = id, className = cls, text = label, contentDescription = "", viewId = "",
        bounds = UiBounds(cx - w / 2, cy - h / 2, cx + w / 2, cy + h / 2),
        isClickable = clickable, isEditable = editable, isScrollable = false, isEnabled = enabled,
        isPasswordRedacted = redacted
    )

    fun screen(vararg nodes: UiNodeInfo, pkg: String = APP, title: String = "Main") =
        ScreenObservation(pkg, title, 1080, 2400, nodes.toList())
}

/** Observations are served from a FIFO queue first, then from [current]. */
class ScriptedVision : VisionEngine(DemoScenarioEngine()) {
    @Volatile var current: ScreenObservation = Obs.screen(Obs.node("n_0", "Continue"))
    private val queue = ConcurrentLinkedQueue<ScreenObservation>()
    val observeCount = AtomicInteger()
    fun enqueue(vararg o: ScreenObservation) { queue.addAll(o) }
    override fun observe(demoMode: Boolean, includeScreenshot: Boolean, redactSensitive: Boolean): ScreenObservation {
        observeCount.incrementAndGet()
        return queue.poll() ?: current
    }
}

/** Plans come from a script; when the script is empty [repeating] (if set) is returned forever. */
class ScriptedPlanner : PlanningEngine(AiProviderRegistry(emptyList()), DemoScenarioEngine()) {
    private val script = ConcurrentLinkedQueue<suspend (ScreenObservation) -> AgentPlanResponse>()
    val historySeen = CopyOnWriteArrayList<List<String>>()
    val planCount = AtomicInteger()
    @Volatile var repeating: AgentToolCall? = null

    fun then(call: AgentToolCall, thought: String = "thinking") {
        script.add { AgentPlanResponse(thought, emptyList(), call) }
    }
    fun thenSuspend(block: suspend (ScreenObservation) -> AgentPlanResponse) { script.add(block) }
    fun thenThrow(e: Exception) { script.add { throw e } }

    override suspend fun planNext(
        goal: String,
        observation: ScreenObservation,
        learnedHints: List<String>,
        recentHistory: List<String>,
        config: ProviderConfig,
        apiKey: String,
        demoMode: Boolean
    ): AgentPlanResponse {
        planCount.incrementAndGet()
        historySeen += recentHistory.toList()
        val step = script.poll()
        if (step != null) return step(observation)
        val rep = repeating ?: error("planner script exhausted")
        return AgentPlanResponse("repeat", emptyList(), rep)
    }
}

class NoopLauncher : AppLaunching {
    override fun launchApp(appNameOrPackage: String) = ActionExecutionResult(true, "noop")
}

class RecordingActions : ActionEngine(NoopLauncher(), DemoScenarioEngine()) {
    val executed = CopyOnWriteArrayList<AgentToolCall>()
    @Volatile var result: (AgentToolCall) -> ActionExecutionResult = { ActionExecutionResult(true, "ok") }
    @Volatile var onExecute: (AgentToolCall) -> Unit = {}
    override suspend fun execute(toolCall: AgentToolCall, observation: ScreenObservation, demoMode: Boolean): ActionExecutionResult {
        executed += toolCall
        onExecute(toolCall)
        return result(toolCall)
    }
}

fun fastLoop(
    maxIterations: Int = 20,
    confirmationTimeoutMs: Long = 5_000L
) = AgentLoopSettings(
    maxIterations = maxIterations,
    confirmationTimeoutMs = confirmationTimeoutMs,
    planningTimeoutMs = 10_000L,
    settleDelayMs = 0L
)

/** A fully wired orchestrator whose device-facing engines are scripted. Live (non-demo) mode. */
class Rig(
    settings: AgentLoopSettings = fastLoop(),
    registry: AiProviderRegistry = AiProviderRegistry(emptyList()),
    /** true = the production engines (needed for Demo Mode, which is scripted inside them); false = scripted fakes. */
    realEngines: Boolean = false
) {
    val dao = FakeNexusDao()
    val repo = NexusMemoryRepository(dao, InMemoryKeyVault())
    val vision = ScriptedVision()
    val planner = ScriptedPlanner()
    val actions = RecordingActions()
    private val demo = DemoScenarioEngine()
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val serviceCalls = CopyOnWriteArrayList<Pair<Boolean, String>>()
    val orch = AgentOrchestrator(
        scope = scope,
        repository = repo,
        providerRegistry = registry,
        visionEngine = if (realEngines) VisionEngine(demo) else vision,
        planningEngine = if (realEngines) PlanningEngine(registry, demo) else planner,
        actionEngine = if (realEngines) ActionEngine(NoopLauncher(), demo) else actions,
        verificationEngine = VerificationEngine(),
        recoveryEngine = RecoveryEngine(),
        memoryEngine = MemoryEngine(repo),
        demoEngine = demo,
        onAutomationStateChanged = { running, summary -> serviceCalls += running to summary },
        loopSettings = settings
    )

    fun startLive(goal: String = "do the thing", confirm: Boolean = true) = orch.startAutomationTask(
        goal = goal, config = ProviderConfig(AiProviderType.GEMINI), apiKey = "key", demoMode = false,
        includeScreenshots = false, redactSensitive = true, confirmSensitiveActions = confirm, memoryEnabled = false
    )

    fun startDemo() = orch.startAutomationTask(
        goal = "demo", config = ProviderConfig(AiProviderType.GEMINI), apiKey = "", demoMode = true,
        includeScreenshots = false, redactSensitive = true, confirmSensitiveActions = true, memoryEnabled = true
    )

    fun status(): String? = dao.lastTask()?.let { dao.taskStatus(it.id) }
    fun banner(): String = orch.runtimeState.value.statusBanner
    fun logOutcomes(): List<String> = dao.logs.value.map { "${it.phase}:${it.outcome}" }

    fun close() {
        orch.dispose()
        scope.coroutineContext[Job]?.cancel()
        EmergencyStopController.resetForTesting()
    }
}

fun awaitUntil(timeoutMs: Long = 5_000L, pollMs: Long = 10L, cond: () -> Boolean): Boolean {
    val end = System.currentTimeMillis() + timeoutMs
    while (System.currentTimeMillis() < end) {
        if (cond()) return true
        Thread.sleep(pollMs)
    }
    return cond()
}
