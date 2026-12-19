package com.example.security

import java.net.URI

/**
 * Validates user-supplied provider endpoints BEFORE they reach OkHttp.
 *
 * Why: OkHttp's Request.Builder.url() throws IllegalArgumentException for malformed URLs, which previously escaped as an
 * app crash (Model Hub -> Test Connection with "localhost:11434/v1"), and a bearer key sent over cleartext HTTP to a
 * non-local host would be exposed on the network. The manifest's network-security-config independently enforces the
 * same cleartext rule at the platform level (defence in depth).
 */
object BaseUrlPolicy {

    sealed interface Result {
        /** [normalized] has no trailing slash and is safe to append "/chat/completions" etc. to. */
        data class Valid(val normalized: String) : Result
        data class Invalid(val message: String) : Result
    }

    /** Exactly the hosts listed in res/xml/network_security_config.xml (the platform enforces the same list). */
    private val cleartextHosts = setOf("localhost", "127.0.0.1", "10.0.2.2")

    fun validate(raw: String): Result {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return Result.Invalid("Base URL is empty.")
        if (trimmed.any { it.isWhitespace() || it.code < 0x20 }) {
            return Result.Invalid("Base URL must not contain spaces or control characters.")
        }
        val uri = try {
            URI(trimmed)
        } catch (e: Exception) {
            return Result.Invalid("Base URL is not a valid URL. Example: https://api.example.com/v1")
        }
        val scheme = uri.scheme?.lowercase()
            ?: return Result.Invalid("Base URL must start with https:// (or http://localhost for a local server).")
        if (scheme != "http" && scheme != "https") {
            return Result.Invalid("Only http:// and https:// URLs are supported (got \"$scheme\"). Did you forget the scheme?")
        }
        val host = uri.host
            ?: return Result.Invalid("Base URL has no valid host name.")
        if (uri.userInfo != null) {
            return Result.Invalid("Credentials inside the URL are not allowed. Use the API key field instead.")
        }
        if (uri.rawQuery != null || uri.rawFragment != null) {
            return Result.Invalid("Base URL must not contain a '?' query string or '#' fragment.")
        }
        if (scheme == "http" && !isLoopbackHost(host)) {
            return Result.Invalid(
                "Cleartext http:// is only allowed for localhost, 127.0.0.1 and the emulator host 10.0.2.2. " +
                    "Use https:// so your API key is not sent unencrypted (for a LAN server use https or an adb/SSH tunnel)."
            )
        }
        return Result.Valid(trimmed.trimEnd('/'))
    }

    fun isLoopbackHost(hostRaw: String): Boolean = hostRaw.trim().lowercase() in cleartextHosts
}

/** Validates API keys so a pasted newline or space cannot corrupt the Authorization header (or crash OkHttp). */
object ApiKeyPolicy {
    const val MAX_LENGTH = 512

    /** @return a user-facing error, or null when the key is acceptable. */
    fun validate(raw: String): String? {
        val key = raw.trim()
        if (key.isEmpty()) return null
        if (key.length > MAX_LENGTH) return "API key is too long (max $MAX_LENGTH characters)."
        if (key.any { it.code < 0x21 || it.code > 0x7E }) {
            return "API key contains spaces, line breaks or non-ASCII characters. Paste the key only."
        }
        return null
    }
}
