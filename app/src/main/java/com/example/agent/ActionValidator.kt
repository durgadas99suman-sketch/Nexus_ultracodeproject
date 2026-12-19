package com.example.agent

import com.example.BuildConfig
import com.example.control.ScreenObservation
import com.example.control.UiNodeInfo
import com.example.security.EmergencyStopController
import com.example.security.PrivacyRedactor

enum class SensitiveCategory(val title: String) {
    SEND_MESSAGE("Send Message / Publish"),
    DELETE_CONTENT("Delete or Destructive Action"),
    PURCHASE("Purchase / Financial Action"),
    SENSITIVE_SETTINGS("Sensitive System or Security Setting")
}

sealed interface ValidationResult {
    data object Allowed : ValidationResult
    data class Blocked(val reason: String) : ValidationResult
    data class RequiresConfirmation(
        val category: SensitiveCategory,
        val actionSummary: String,
        val targetLabel: String
    ) : ValidationResult
}

/**
 * Deterministic safety & bounds validator for all structured AI tool calls.
 * Never allows bypassing lock screens, permission dialogs, password fields, or Emergency Stop.
 *
 * Audit changes (each covered by ActionValidatorHardeningTest):
 *  - tap_coordinates / swipe are now subject to the same sensitive-action gate as tap_node (previously a coordinate tap
 *    on a "Delete"/"Pay" button skipped confirmation entirely).
 *  - Keyword matching is word-boundary based; "typing"/"shipping" no longer trip the "pin" credential rule and
 *    "Resend code" no longer counts as "send".
 *  - Taps exactly at screenWidth/screenHeight (one pixel off-screen) are rejected.
 *  - The agent may not drive NEXUS's own control panel (it could otherwise switch off its own safety settings).
 *  - A model-supplied expected_label that matches nothing about the target node is rejected (hallucinated node id).
 */
object ActionValidator {

    const val MAX_TYPED_CHARS = 2_000

    private val purchasePattern = wordPattern(
        "buy(?:ing)?", "pay(?:ment|ments|ing)?", "purchas(?:e|es|ing)", "check ?out", "subscrib(?:e|ing)",
        "confirm order", "place order", "order now", "transfer", "donat(?:e|ion)",
        // payment brands (a bare "PayPal" button used to match the old substring rule for "pay")
        "paypal", "venmo", "zelle", "cash app", "apple pay", "google pay"
    )
    private val deletePattern = wordPattern(
        "delet(?:e|ing)", "remov(?:e|ing)", "eras(?:e|ing)", "wip(?:e|ing)", "uninstall(?:ing)?",
        "clear all", "discard", "trash"
    )
    private val sendPattern = wordPattern(
        "send(?:ing)?", "post(?:ing)?", "publish(?:ing)?", "submit message", "reply", "tweet", "share now"
    )
    private val settingsPattern = wordPattern(
        "security", "password", "pin", "biometrics?", "fingerprint", "face unlock",
        "factory reset", "developer options", "accessibility", "device admin(?:istrator)?", "permissions?"
    )

    private fun wordPattern(vararg alternatives: String) =
        Regex("\\b(?:" + alternatives.joinToString("|") + ")\\b", RegexOption.IGNORE_CASE)

    fun validate(
        toolCall: AgentToolCall,
        observation: ScreenObservation,
        emergencyStopped: Boolean = EmergencyStopController.isStopped,
        confirmSensitiveActions: Boolean = true,
        ownPackage: String = BuildConfig.APPLICATION_ID
    ): ValidationResult {
        if (emergencyStopped) {
            return ValidationResult.Blocked("Emergency Stop is active. Reset required before executing actions.")
        }

        if (observation.isProtectedBlocked || PrivacyRedactor.isProtectedSystemPackage(observation.packageName)) {
            if (toolCall !is AgentToolCall.RequestUserHelp && toolCall !is AgentToolCall.WaitAndObserve) {
                return ValidationResult.Blocked(
                    "Protected OS screen (${observation.packageName}) detected. Security, lock screens, and permission dialogs cannot be automated."
                )
            }
        }

        if (observation.packageName == ownPackage && toolCall.isScreenInteraction()) {
            return ValidationResult.Blocked(
                "The current screen is NEXUS's own control panel, which the agent may not operate. " +
                    "Use open_app to switch to the target app first."
            )
        }

        return when (toolCall) {
            is AgentToolCall.TapCoordinates -> validateTapCoordinates(toolCall, observation, confirmSensitiveActions)

            is AgentToolCall.Swipe -> {
                val maxW = observation.screenWidth.coerceAtLeast(1)
                val maxH = observation.screenHeight.coerceAtLeast(1)
                if (toolCall.startX !in 0 until maxW || toolCall.endX !in 0 until maxW ||
                    toolCall.startY !in 0 until maxH || toolCall.endY !in 0 until maxH
                ) {
                    ValidationResult.Blocked("Swipe coordinates exceed screen bounds ${maxW}x$maxH.")
                } else {
                    ValidationResult.Allowed
                }
            }

            is AgentToolCall.TapNode -> {
                val node = observation.nodes.firstOrNull { it.nodeId == toolCall.nodeId }
                    ?: return ValidationResult.Blocked("Target node '${toolCall.nodeId}' is not present on the current screen.")
                if (!node.isEnabled) {
                    return ValidationResult.Blocked("Target '${node.primaryLabel()}' is currently disabled.")
                }
                if (node.isPasswordRedacted) {
                    return ValidationResult.Blocked("Blocked interaction with credential/password/OTP field.")
                }
                if (!labelsCompatible(toolCall.expectedLabel, node)) {
                    return ValidationResult.Blocked(
                        "Node '${toolCall.nodeId}' is labelled '${node.primaryLabel()}', which does not match the " +
                            "expected label '${toolCall.expectedLabel}'. Re-read the screen and pick the correct node."
                    )
                }
                checkSensitiveNode(node, toolCall.rationale, confirmSensitiveActions) ?: ValidationResult.Allowed
            }

            is AgentToolCall.TypeText -> validateTypeText(toolCall, observation)

            is AgentToolCall.OpenApp -> {
                val target = toolCall.appNameOrPackage.trim().lowercase()
                if (PrivacyRedactor.isProtectedSystemPackage(target)) {
                    return ValidationResult.Blocked("Opening protected security package '$target' is not permitted.")
                }
                ValidationResult.Allowed
            }

            is AgentToolCall.Scroll,
            is AgentToolCall.PressBack,
            is AgentToolCall.WaitAndObserve,
            is AgentToolCall.CompleteTask,
            is AgentToolCall.RequestUserHelp -> ValidationResult.Allowed
        }
    }

    private fun AgentToolCall.isScreenInteraction(): Boolean =
        this is AgentToolCall.TapNode || this is AgentToolCall.TapCoordinates || this is AgentToolCall.Swipe ||
            this is AgentToolCall.Scroll || this is AgentToolCall.TypeText

    private fun validateTapCoordinates(
        call: AgentToolCall.TapCoordinates,
        observation: ScreenObservation,
        confirmSensitiveActions: Boolean
    ): ValidationResult {
        if (call.x !in 0 until observation.screenWidth.coerceAtLeast(1) ||
            call.y !in 0 until observation.screenHeight.coerceAtLeast(1)
        ) {
            return ValidationResult.Blocked(
                "Tap coordinates (${call.x}, ${call.y}) are outside display bounds ${observation.screenWidth}x${observation.screenHeight}."
            )
        }

        // Resolve what is actually under the finger and apply the same rules as tap_node.
        val under = observation.nodes
            .filter { it.bounds.contains(call.x, call.y) }
            .sortedWith(
                compareByDescending<UiNodeInfo> { it.isClickable || it.isEditable }
                    .thenBy { it.bounds.width.toLong() * it.bounds.height.toLong() }
            )
        if (under.any { it.isPasswordRedacted }) {
            return ValidationResult.Blocked("Blocked interaction with credential/password/OTP field.")
        }
        for (node in under) {
            checkSensitiveNode(node, call.rationale, confirmSensitiveActions)?.let { return it }
        }
        if (under.isEmpty() && confirmSensitiveActions) {
            // Nothing resolvable under the point (canvas / WebView / game): fall back to what the model says it is doing.
            classify(call.rationale)?.let { category ->
                return ValidationResult.RequiresConfirmation(
                    category = category,
                    actionSummary = "Tap (${call.x}, ${call.y}) — ${call.rationale}",
                    targetLabel = "(${call.x}, ${call.y})"
                )
            }
        }
        return ValidationResult.Allowed
    }

    private fun validateTypeText(call: AgentToolCall.TypeText, observation: ScreenObservation): ValidationResult {
        if (call.text.isEmpty()) {
            return ValidationResult.Blocked("Cannot type empty text.")
        }
        if (call.text.length > MAX_TYPED_CHARS) {
            return ValidationResult.Blocked("Text is too long to type automatically (max $MAX_TYPED_CHARS characters).")
        }
        val node = call.nodeId?.let { id -> observation.nodes.firstOrNull { it.nodeId == id } }
        if (call.nodeId != null && node == null) {
            return ValidationResult.Blocked("Input node '${call.nodeId}' not found on screen.")
        }
        if (node?.isPasswordRedacted == true) {
            return ValidationResult.Blocked("Password, OTP, and payment fields cannot be automated or captured.")
        }
        // Token-based: the node's own label/hint/id, the model's expected label and its stated rationale.
        if (PrivacyRedactor.isSensitiveText(node?.text, node?.contentDescription, node?.viewId, call.expectedLabel, call.rationale)) {
            return ValidationResult.Blocked("Sensitive credential input blocked by privacy guardrail.")
        }
        if (PrivacyRedactor.looksLikeSecretData(call.text)) {
            return ValidationResult.Blocked(
                "The text to type looks like a card number, one-time code, SSN or API key. NEXUS never enters those automatically."
            )
        }
        return ValidationResult.Allowed
    }

    /** Lenient sanity check that the model's expected_label plausibly refers to [node]. Blank expectation = no check. */
    internal fun labelsCompatible(expected: String, node: UiNodeInfo): Boolean {
        val e = normalizeLabel(expected)
        if (e.isEmpty()) return true
        val candidates = listOf(
            node.text, node.contentDescription, node.viewId.substringAfterLast('/'),
            node.primaryLabel(), node.className.substringAfterLast('.')
        )
        return candidates.any { c ->
            val n = normalizeLabel(c)
            n.isNotEmpty() && (n.contains(e) || (n.length >= 3 && e.contains(n)))
        }
    }

    private fun normalizeLabel(s: String): String = s.lowercase().filter { it.isLetterOrDigit() }

    private fun classify(text: String): SensitiveCategory? = when {
        purchasePattern.containsMatchIn(text) -> SensitiveCategory.PURCHASE
        deletePattern.containsMatchIn(text) -> SensitiveCategory.DELETE_CONTENT
        sendPattern.containsMatchIn(text) -> SensitiveCategory.SEND_MESSAGE
        settingsPattern.containsMatchIn(text) -> SensitiveCategory.SENSITIVE_SETTINGS
        else -> null
    }

    private fun checkSensitiveNode(
        node: UiNodeInfo,
        rationale: String,
        confirmSensitiveActions: Boolean
    ): ValidationResult.RequiresConfirmation? {
        if (!confirmSensitiveActions) return null
        val category = classify("${node.primaryLabel()} ${node.contentDescription} $rationale") ?: return null
        return ValidationResult.RequiresConfirmation(
            category = category,
            actionSummary = "Tap '${node.primaryLabel()}' — $rationale",
            targetLabel = node.primaryLabel()
        )
    }
}
