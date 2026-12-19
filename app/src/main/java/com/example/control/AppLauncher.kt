package com.example.control

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import com.example.security.EmergencyStopController
import com.example.security.PrivacyRedactor

/** Seam so the agent loop can be tested without a real Context / PackageManager. */
interface AppLaunching {
    fun launchApp(appNameOrPackage: String): ActionExecutionResult
}

/**
 * Pure ranking of launchable apps for a user/model supplied name (unit-tested).
 * The old code launched the FIRST app whose label merely *contained* the query in arbitrary PackageManager order
 * ("Maps" could open "Google Maps Go" or "Maps.me" nondeterministically). Now: exact > prefix > whole word > substring,
 * ties broken by shorter label then alphabetically, so the result is deterministic.
 */
object AppMatcher {
    data class Candidate(val label: String, val packageName: String)

    fun rank(query: String, candidates: List<Candidate>): List<Candidate> {
        val q = query.trim()
        if (q.isEmpty()) return emptyList()
        fun score(c: Candidate): Int = when {
            c.label.equals(q, ignoreCase = true) || c.packageName.equals(q, ignoreCase = true) -> 0
            c.label.startsWith(q, ignoreCase = true) -> 1
            c.label.split(Regex("[^\\p{L}\\p{N}]+")).any { it.equals(q, ignoreCase = true) } -> 2
            c.label.contains(q, ignoreCase = true) -> 3
            else -> Int.MAX_VALUE
        }
        return candidates
            .filter { score(it) != Int.MAX_VALUE }
            .sortedWith(
                compareBy<Candidate> { score(it) }
                    .thenBy { it.label.length }
                    .thenBy { it.label.lowercase() }
            )
    }
}

class AppLauncher(private val context: Context) : AppLaunching {

    override fun launchApp(appNameOrPackage: String): ActionExecutionResult {
        if (EmergencyStopController.isStopped) {
            return ActionExecutionResult(false, "App launch aborted", "Emergency Stop is active")
        }
        val query = appNameOrPackage.trim()
        if (query.isEmpty()) {
            return ActionExecutionResult(false, "Invalid app name", "Empty app identifier")
        }
        if (PrivacyRedactor.isProtectedSystemPackage(query)) {
            return ActionExecutionResult(false, "Blocked protected package", "Security boundary prevented opening $query")
        }

        val pm = context.packageManager
        val directIntent = pm.getLaunchIntentForPackage(query)
        if (directIntent != null) {
            directIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            return runCatching {
                context.startActivity(directIntent)
                ActionExecutionResult(true, "Launch requested for package $query")
            }.getOrElse {
                ActionExecutionResult(false, "Failed to launch $query", it.message)
            }
        }

        val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val candidates = pm.queryIntentActivities(launcherIntent, PackageManager.MATCH_ALL)
            .map { AppMatcher.Candidate(it.loadLabel(pm).toString(), it.activityInfo.packageName) }
            .distinctBy { it.packageName }
        val best = AppMatcher.rank(query, candidates).firstOrNull()
            ?: return ActionExecutionResult(
                success = false,
                summary = "App '$query' not installed",
                errorReason = "No launchable app matching '$query' was found on this device"
            )

        // The query-string check above cannot see what a *name* resolves to ("Bitwarden" -> com.x8bit.bitwarden).
        if (PrivacyRedactor.isProtectedSystemPackage(best.packageName)) {
            return ActionExecutionResult(
                false,
                "Blocked protected package",
                "'${best.label}' (${best.packageName}) is a protected security app and cannot be opened by the agent"
            )
        }

        val launch = pm.getLaunchIntentForPackage(best.packageName)
            ?: return ActionExecutionResult(false, "No launch intent for ${best.packageName}", "Missing launch activity")
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching {
            context.startActivity(launch)
            ActionExecutionResult(true, "Launch requested: ${best.label} (${best.packageName})")
        }.getOrElse {
            ActionExecutionResult(false, "Launch error for ${best.packageName}", it.message)
        }
    }
}
