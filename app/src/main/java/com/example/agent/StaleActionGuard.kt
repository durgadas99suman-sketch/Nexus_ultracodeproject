package com.example.agent

import com.example.control.ScreenObservation
import com.example.control.UiNodeInfo
import kotlin.math.hypot
import kotlin.math.max

/**
 * Protects against acting on a screen that no longer exists.
 *
 * Between observing the screen and executing the model's action there is a slow AI round-trip (seconds) and possibly a
 * wait for user confirmation (minutes). The UI can change in that time: a permission dialog can appear, a list can
 * reorder, the user can switch apps. Node ids are only list indexes (n_7) and coordinates are absolute, so executing the
 * plan as-is could tap "Allow", "Delete" or a different app entirely.
 *
 * The orchestrator therefore re-observes immediately before acting and asks this guard whether the planned target still
 * exists. If it does, the call is RE-BOUND to the fresh node (new id/bounds); if not, the action is dropped and the
 * model re-plans from the fresh screen.
 */
object StaleActionGuard {

    sealed interface Verdict {
        /** Execute [call] against the fresh observation (already re-bound to the fresh node where applicable). */
        data class Fresh(val call: AgentToolCall) : Verdict
        data class Stale(val reason: String) : Verdict

        /** The model referenced a node that was never on the screen it was shown (hallucinated id): a safety block, not staleness. */
        data class UnknownTarget(val reason: String) : Verdict
    }

    fun check(call: AgentToolCall, planned: ScreenObservation, fresh: ScreenObservation): Verdict {
        when (call) {
            is AgentToolCall.OpenApp,
            is AgentToolCall.WaitAndObserve,
            is AgentToolCall.CompleteTask,
            is AgentToolCall.RequestUserHelp,
            is AgentToolCall.PressBack -> return Verdict.Fresh(call)
            else -> Unit
        }

        if (fresh.packageName != planned.packageName) {
            return Verdict.Stale("the foreground app changed from ${planned.packageName} to ${fresh.packageName}")
        }

        return when (call) {
            is AgentToolCall.TapNode -> {
                val plannedNode = planned.nodes.firstOrNull { it.nodeId == call.nodeId }
                    ?: return Verdict.UnknownTarget("node ${call.nodeId} is not present on the screen that was observed")
                val match = rebind(plannedNode, fresh)
                    ?: return Verdict.Stale("'${plannedNode.primaryLabel()}' moved or disappeared")
                Verdict.Fresh(call.copy(nodeId = match.nodeId))
            }

            is AgentToolCall.TypeText -> {
                if (call.nodeId == null) {
                    windowChangedReason(planned, fresh)?.let { Verdict.Stale(it) } ?: Verdict.Fresh(call)
                } else {
                    val plannedNode = planned.nodes.firstOrNull { it.nodeId == call.nodeId }
                        ?: return Verdict.UnknownTarget("input node ${call.nodeId} is not present on the screen that was observed")
                    val match = rebind(plannedNode, fresh)
                        ?: return Verdict.Stale("input field '${plannedNode.primaryLabel()}' moved or disappeared")
                    Verdict.Fresh(call.copy(nodeId = match.nodeId))
                }
            }

            is AgentToolCall.TapCoordinates,
            is AgentToolCall.Swipe,
            is AgentToolCall.Scroll ->
                windowChangedReason(planned, fresh)?.let { Verdict.Stale(it) } ?: Verdict.Fresh(call)

        }
    }

    /** @return a human-readable reason if the window/screen title changed, else null. */
    private fun windowChangedReason(planned: ScreenObservation, fresh: ScreenObservation): String? {
        val a = planned.activityHint.trim()
        val b = fresh.activityHint.trim()
        return if (a.isNotEmpty() && b.isNotEmpty() && !a.equals(b, ignoreCase = true)) {
            "the window changed from '$a' to '$b'"
        } else {
            null
        }
    }

    /** Same role + same label, closest to where it used to be; must not have drifted more than [tolerancePx]. */
    private fun rebind(plannedNode: UiNodeInfo, fresh: ScreenObservation): UiNodeInfo? {
        val tolerancePx = max(48.0, fresh.screenWidth * 0.05)
        return fresh.nodes
            .asSequence()
            .filter {
                it.className == plannedNode.className &&
                    it.primaryLabel().equals(plannedNode.primaryLabel(), ignoreCase = true)
            }
            .map { it to distance(it, plannedNode) }
            .filter { it.second <= tolerancePx }
            .minByOrNull { it.second }
            ?.first
    }

    private fun distance(a: UiNodeInfo, b: UiNodeInfo): Double =
        hypot((a.bounds.centerX - b.bounds.centerX).toDouble(), (a.bounds.centerY - b.bounds.centerY).toDouble())
}
