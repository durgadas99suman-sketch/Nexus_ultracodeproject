package com.example.security

import java.util.concurrent.CopyOnWriteArraySet
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import okhttp3.Call

data class EmergencyStopState(
    val isStopped: Boolean = false,
    val reason: String? = null,
    val triggeredAtMillis: Long? = null,
    val source: String? = null
)

/** Thrown (as a cancellation) by cooperative checkpoints when the Emergency Stop latch is set. */
class EmergencyStopActiveException : CancellationException("Emergency Stop is active")

/**
 * Local, AI-independent Emergency Stop controller.
 *
 * Guarantees (see EmergencyStopControllerTest / EmergencyStopRegressionTest):
 *  - Works with no network and no AI provider: it is a plain in-process latch.
 *  - [triggerEmergencyStop] flips the latch FIRST, then cancels every registered coroutine Job and in-flight HTTP Call,
 *    then runs stop listeners (orchestrator, capture service, foreground service teardown...).
 *  - Registration is atomic with the latch: a Job/Call registered while (or after) a stop is triggered is cancelled
 *    immediately; it can never slip through between the "is stopped?" check and the insert.
 *  - The latch is only cleared by [resetByUser]. It is intentionally NOT persisted: after a process restart there is no
 *    running automation (nothing is ever resumed from disk), so there is nothing left to stop.
 */
object EmergencyStopController {

    private val _state = MutableStateFlow(EmergencyStopState())
    val state: StateFlow<EmergencyStopState> = _state.asStateFlow()

    /** Guards the latch transition together with the Job/Call sets so register/trigger are mutually atomic. */
    private val lock = Any()
    private val activeJobs = LinkedHashSet<Job>()
    private val activeCalls = LinkedHashSet<Call>()
    private val stopListeners = CopyOnWriteArraySet<() -> Unit>()
    private val resetListeners = CopyOnWriteArraySet<() -> Unit>()

    val isStopped: Boolean
        get() = _state.value.isStopped

    /** Cooperative checkpoint: call between side-effecting steps. Throws a CancellationException while stopped. */
    fun throwIfStopped() {
        if (isStopped) throw EmergencyStopActiveException()
    }

    fun registerJob(job: Job) {
        val cancelNow: Boolean
        synchronized(lock) {
            cancelNow = _state.value.isStopped
            if (!cancelNow) activeJobs.add(job)
        }
        if (cancelNow) {
            job.cancel()
            return
        }
        job.invokeOnCompletion { synchronized(lock) { activeJobs.remove(job) } }
    }

    fun registerCall(call: Call) {
        val cancelNow: Boolean
        synchronized(lock) {
            cancelNow = _state.value.isStopped
            if (!cancelNow) activeCalls.add(call)
        }
        if (cancelNow) call.cancel()
    }

    fun unregisterCall(call: Call) {
        synchronized(lock) { activeCalls.remove(call) }
    }

    fun addStopListener(listener: () -> Unit) {
        stopListeners.add(listener)
    }

    fun removeStopListener(listener: () -> Unit) {
        stopListeners.remove(listener)
    }

    fun addResetListener(listener: () -> Unit) {
        resetListeners.add(listener)
    }

    fun removeResetListener(listener: () -> Unit) {
        resetListeners.remove(listener)
    }

    fun triggerEmergencyStop(
        reason: String = "Manual Emergency Stop activated by user",
        source: String = "UI"
    ) {
        val jobs: List<Job>
        val calls: List<Call>
        synchronized(lock) {
            // Keep the first trigger's reason/source if a second stop arrives (e.g. notification + overlay).
            if (!_state.value.isStopped) {
                _state.value = EmergencyStopState(
                    isStopped = true,
                    reason = reason,
                    triggeredAtMillis = System.currentTimeMillis(),
                    source = source
                )
            }
            jobs = activeJobs.toList()
            activeJobs.clear()
            calls = activeCalls.toList()
            activeCalls.clear()
        }

        // Cancel outside the lock: completion handlers re-enter the lock.
        jobs.forEach { runCatching { it.cancel() } }
        calls.forEach { runCatching { it.cancel() } }
        stopListeners.forEach { runCatching { it() } }
    }

    fun resetByUser() {
        _state.value = EmergencyStopState(isStopped = false)
        resetListeners.forEach { runCatching { it() } }
    }

    /** Test hook: wipes latch, registrations and listeners so tests do not leak state into each other. */
    internal fun resetForTesting() {
        synchronized(lock) {
            _state.value = EmergencyStopState()
            activeJobs.clear()
            activeCalls.clear()
        }
        stopListeners.clear()
        resetListeners.clear()
    }
}

/**
 * Launches [block] so that the resulting Job is registered with the [EmergencyStopController] BEFORE it can run a single
 * instruction. If a stop is already latched the Job is cancelled and the body never executes.
 */
fun CoroutineScope.launchStoppable(
    context: CoroutineContext = EmptyCoroutineContext,
    block: suspend CoroutineScope.() -> Unit
): Job {
    val job = launch(context, start = CoroutineStart.LAZY, block = block)
    EmergencyStopController.registerJob(job)
    job.start()
    return job
}
