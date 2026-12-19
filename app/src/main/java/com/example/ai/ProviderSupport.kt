package com.example.ai

import com.example.security.ApiKeyPolicy
import com.example.security.BaseUrlPolicy
import com.example.security.EmergencyStopController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import okhttp3.Call

/** Outcome of everything that can be validated before touching the network. */
internal sealed interface Preflight {
    /** [baseUrl] is normalised (no trailing slash). */
    data class Ok(val baseUrl: String) : Preflight
    data class Fail(val message: String) : Preflight
}

internal object ProviderSupport {

    fun preflight(providerName: String, requiresKey: Boolean, apiKey: String, baseUrl: String): Preflight {
        if (EmergencyStopController.isStopped) {
            return Preflight.Fail("Emergency Stop is active. Reset before sending requests.")
        }
        if (apiKey.isBlank() && requiresKey) {
            return Preflight.Fail("Missing $providerName API key.")
        }
        ApiKeyPolicy.validate(apiKey)?.let { return Preflight.Fail(it) }
        return when (val v = BaseUrlPolicy.validate(baseUrl)) {
            is BaseUrlPolicy.Result.Valid -> Preflight.Ok(v.normalized)
            is BaseUrlPolicy.Result.Invalid -> Preflight.Fail(v.message)
        }
    }

    /**
     * Gemini model ids go into a URL path. Accepts "gemini-2.5-flash" and "models/gemini-2.5-flash"; rejects anything
     * that could alter the path (slashes, '?', '#', spaces...).
     */
    fun sanitizeGeminiModel(model: String): String? {
        val id = model.trim().removePrefix("models/")
        return id.takeIf { it.isNotEmpty() && it.length <= 100 && it.all { c -> c.isLetterOrDigit() || c == '.' || c == '-' || c == '_' } }
    }
}

/**
 * Runs a BLOCKING OkHttp call on an IO thread such that cancelling the calling coroutine immediately cancels the HTTP
 * call (which unblocks the thread). Plain `withContext(IO) { call.execute() }` cannot be interrupted: a "Stop" pressed
 * while the server was slow left the request (and its billing) running until the server answered.
 */
internal suspend fun <T> Call.runCancellable(block: (Call) -> T): T {
    val call = this
    return try {
        coroutineScope {
            val worker = async(Dispatchers.IO) { block(call) }
            try {
                worker.await()
            } finally {
                // isCompleted (not isActive): a cancelled-but-still-blocked worker is "not active" yet not complete.
                if (!worker.isCompleted) call.cancel()
            }
        }
    } catch (e: Exception) {
        // If the CALLER was cancelled, the worker's IOException("Canceled") is only a consequence of our own call.cancel().
        // Structured concurrency would let that exception outrank the CancellationException, turning a user abort into a
        // "network error" (task recorded as FAILED). Surface the cancellation instead.
        currentCoroutineContext().ensureActive()
        throw e
    }
}
