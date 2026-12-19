package com.example.control

data class UiBounds(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int
) {
    val centerX: Int get() = (left + right) / 2
    val centerY: Int get() = (top + bottom) / 2
    val width: Int get() = (right - left).coerceAtLeast(0)
    val height: Int get() = (bottom - top).coerceAtLeast(0)

    fun contains(x: Int, y: Int): Boolean = x in left until right && y in top until bottom
}

data class UiNodeInfo(
    val nodeId: String,
    val className: String,
    val text: String,
    val contentDescription: String,
    val viewId: String,
    val bounds: UiBounds,
    val isClickable: Boolean,
    val isEditable: Boolean,
    val isScrollable: Boolean,
    val isEnabled: Boolean,
    val isPasswordRedacted: Boolean = false,
    /** True when ANY text of this node was altered by redaction (card/OTP/SSN/API-key patterns). Used to withhold screenshots. */
    val textRedacted: Boolean = false
) {
    fun primaryLabel(): String = when {
        text.isNotBlank() -> text
        contentDescription.isNotBlank() -> contentDescription
        viewId.isNotBlank() -> viewId.substringAfterLast('/')
        else -> className.substringAfterLast('.')
    }

    val isInteractive: Boolean get() = isClickable || isEditable || isScrollable
}

data class ScreenObservation(
    val packageName: String,
    val activityHint: String,
    val screenWidth: Int,
    val screenHeight: Int,
    val nodes: List<UiNodeInfo>,
    val screenshotBase64Jpeg: String? = null,
    val isDemoMode: Boolean = false,
    val isProtectedBlocked: Boolean = false,
    val timestampMillis: Long = System.currentTimeMillis(),
    /** True when the AccessibilityService is not bound at all (as opposed to a screen that merely has no nodes). */
    val accessibilityUnavailable: Boolean = false
) {
    /**
     * Compact, prompt-injection-hardened text view of the screen for the model.
     * - Labels are single-line, length-capped and have angle brackets neutralised so on-screen text cannot forge the
     *   <screen_observation> delimiters used by the planner prompt.
     * - When more nodes exist than fit, interactive nodes are listed first (they are the ones the agent can act on);
     *   node ids are unaffected so tool calls stay valid.
     */
    fun toCompactPromptText(maxNodes: Int = 48): String {
        if (isProtectedBlocked) {
            return "PROTECTED SCREEN ($packageName): Content redacted and automation blocked by privacy/security policy."
        }
        val header = buildString {
            appendLine("App Package: $packageName (${sanitizeForPrompt(activityHint.ifBlank { "main" })})")
            appendLine("Display Size: ${screenWidth}x${screenHeight} | Demo=$isDemoMode | ScreenshotAttached=${screenshotBase64Jpeg != null}")
            appendLine("Visible Interactive & Informational Elements (${nodes.size} total):")
        }
        val lines = selectNodesForPrompt(maxNodes).joinToString("\n") { node ->
            val flags = buildList {
                if (node.isClickable) add("clickable")
                if (node.isEditable) add("editable")
                if (node.isScrollable) add("scrollable")
                if (!node.isEnabled) add("disabled")
                if (node.isPasswordRedacted) add("redacted")
            }.joinToString(",")
            "- [${node.nodeId}] ${sanitizeForPrompt(node.primaryLabel())} | role=${node.className.substringAfterLast('.')} | bounds=(${node.bounds.left},${node.bounds.top},${node.bounds.right},${node.bounds.bottom}) | flags=[$flags]"
        }
        return header + lines
    }

    internal fun selectNodesForPrompt(maxNodes: Int): List<UiNodeInfo> {
        if (nodes.size <= maxNodes) return nodes
        val interactive = nodes.filter { it.isInteractive }
        val picked = LinkedHashSet<String>()
        interactive.take(maxNodes).forEach { picked += it.nodeId }
        if (picked.size < maxNodes) {
            nodes.filter { it.nodeId !in picked }.take(maxNodes - picked.size).forEach { picked += it.nodeId }
        }
        return nodes.filter { it.nodeId in picked }
    }

    companion object {
        private const val MAX_LABEL_CHARS = 100

        internal fun sanitizeForPrompt(raw: String): String {
            val single = raw.replace(Regex("\\s+"), " ").trim()
                .replace('<', '‹').replace('>', '›')
            return if (single.length > MAX_LABEL_CHARS) single.take(MAX_LABEL_CHARS) + "…" else single
        }
    }
}

data class ActionExecutionResult(
    val success: Boolean,
    val summary: String,
    val errorReason: String? = null
)

data class DeviceControlStatus(
    val accessibilityConnected: Boolean = false,
    val mediaProjectionActive: Boolean = false,
    val overlayPermissionGranted: Boolean = false,
    val notificationsGranted: Boolean = false,
    val foregroundServiceRunning: Boolean = false,
    val floatingOverlayVisible: Boolean = false,
    val activePackage: String = "None"
)
