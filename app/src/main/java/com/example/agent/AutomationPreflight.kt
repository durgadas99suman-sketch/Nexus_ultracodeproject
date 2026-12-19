package com.example.agent

/**
 * Checks that must hold before a LIVE (non-demo) task is allowed to start. Pure function so it is unit-tested.
 *
 * Why the stop-control rule exists: while the agent drives other apps, NEXUS's own screen is not visible, so the in-app
 * Emergency Stop button cannot be reached. The only controls that stay reachable are the foreground-service
 * notification (needs the notification permission on Android 13+) and the optional floating STOP overlay. If neither is
 * available the user cannot stop the agent without fighting it for the screen, so the task is refused.
 */
object AutomationPreflight {
    fun check(
        accessibilityBound: Boolean,
        providerRequiresKey: Boolean,
        hasApiKey: Boolean,
        providerName: String,
        notificationsGranted: Boolean,
        overlayUsable: Boolean
    ): String? {
        if (!accessibilityBound) {
            return "Enable the NEXUS Accessibility Service first (Control Center → Accessibility). " +
                "Without it the agent cannot see or operate other apps."
        }
        if (providerRequiresKey && !hasApiKey) {
            return "Add your $providerName API key in Model Hub first (or switch to Demo Mode)."
        }
        if (!notificationsGranted && !overlayUsable) {
            return "Live automation needs a stop control that stays reachable while other apps are on screen. " +
                "Allow notifications (the foreground notification carries the Emergency Stop button) " +
                "or enable the floating STOP overlay in Settings."
        }
        return null
    }
}
