package com.example.security

/**
 * Redacts passwords, OTP codes, payment details, API-key-like secrets and protected system screens
 * before UI data is stored or transmitted to an AI provider.
 *
 * Matching is TOKEN based (words / camelCase parts / snake_case parts), not raw substring based. The previous substring
 * matching flagged harmless text such as "Shopping cart", "Typing indicator" or "mapping_view" because they contain
 * "pin" / "otp" as part of a longer word, which blinded the agent and blocked legitimate typing.
 */
object PrivacyRedactor {

    private val protectedPackages = setOf(
        // System security surfaces
        "android",
        "com.android.systemui",
        "com.google.android.permissioncontroller",
        "com.android.permissioncontroller",
        "com.android.packageinstaller",
        "com.google.android.packageinstaller",
        "com.android.settings.password",
        "com.android.credentialmanager",
        "com.android.keychain",
        "com.android.certinstaller",
        // Google sign-in / passkey / autofill sheets are hosted by Play Services
        "com.google.android.gms",
        // Password managers
        "com.onepassword.android",
        "com.agilebits.onepassword",
        "com.lastpass.lpandroid",
        "com.x8bit.bitwarden",
        "com.dashlane",
        "org.keepassdroid",
        "keepass2android.keepass2android",
        "com.kunzisoft.keepass.free",
        "com.kunzisoft.keepass.libre",
        "com.callpod.android_apps.keeper",
        "com.nordpass.android.app.password.manager",
        "io.enpass.app",
        "proton.android.pass",
        // Authenticators (they display live one-time codes)
        "com.google.android.apps.authenticator2",
        "com.azure.authenticator",
        "com.authy.authy",
        "com.twofasapp",
        "com.beemdevelopment.aegis",
        "com.duosecurity.duomobile",
        "com.yubico.yubioath",
        // Wallets
        "com.google.android.apps.walletnfcrel",
        "com.samsung.android.spay"
    )

    // Single words or multi-word phrases, compared against normalised tokens (see normalizeTokens).
    private val credentialHints = listOf(
        "password", "passcode", "passphrase", "passwd", "pwd", "pin", "secret"
    )

    private val otpHints = listOf(
        "otp", "one time", "verification code", "auth code", "authentication code",
        "security code", "2fa", "mfa", "sms code", "login code", "step verification"
    )

    private val paymentHints = listOf(
        "card number", "credit card", "debit card", "cvv", "cvc", "cvv2", "expiration", "expiry",
        "routing number", "account number", "iban", "ssn", "social security"
    )

    // lower->Upper ("cardNumber") and ACRONYM->Word ("OTPCode"); digits are NOT a boundary, so "2FA"/"CVV2" stay intact.
    private val camelBoundary = Regex("(?<=[a-z])(?=[A-Z])|(?<=[A-Z])(?=[A-Z][a-z])")
    private val nonAlphanumeric = Regex("[^A-Za-z0-9]+")

    private val secretTokenPattern = Regex(
        "\\b(?:sk-[A-Za-z0-9_-]{16,}|AIza[0-9A-Za-z_-]{20,}|gsk_[A-Za-z0-9]{20,}|gh[pousr]_[A-Za-z0-9]{20,}|xox[abprs]-[A-Za-z0-9-]{10,})"
    )
    private val ssnPattern = Regex("\\b\\d{3}-\\d{2}-\\d{4}\\b")
    private val cardPattern = Regex("\\b(?:\\d[ -]*?){13,19}\\b")
    private val otpInlinePattern = Regex(
        "(?i)(otp|code|pin|verification|passcode)\\s*(?:is|:|#)?\\s*(\\d{4,8})\\b"
    )

    fun isProtectedSystemPackage(packageName: String?): Boolean {
        if (packageName.isNullOrBlank()) return false
        return protectedPackages.any { packageName.equals(it, ignoreCase = true) }
    }

    /**
     * Lower-cases and splits every part into alphanumeric tokens (camelCase and snake_case aware) and returns them as
     * " tok1 tok2 | tok3 " so whole words/phrases can be matched with contains(" word "). A '|' separates the parts so a
     * phrase can never span two different fields.
     */
    internal fun normalizeTokens(vararg parts: String?): String {
        val sb = StringBuilder(" ")
        for (part in parts) {
            if (part.isNullOrBlank()) continue
            camelBoundary.replace(part, " ")
                .split(nonAlphanumeric)
                .filter { it.isNotEmpty() }
                .forEach { sb.append(it.lowercase()).append(' ') }
            sb.append("| ")
        }
        return sb.toString()
    }

    /** True if any of [parts] (labels, hints, view ids, rationales...) names a credential / OTP / payment concept. */
    fun isSensitiveText(vararg parts: String?): Boolean {
        val normalized = normalizeTokens(*parts)
        return credentialHints.any { normalized.contains(" $it ") } ||
            otpHints.any { normalized.contains(" $it ") } ||
            paymentHints.any { normalized.contains(" $it ") }
    }

    fun isSensitiveNode(
        isPassword: Boolean,
        hintText: String?,
        contentDescription: String?,
        viewId: String?
    ): Boolean {
        if (isPassword) return true
        return isSensitiveText(hintText, contentDescription, viewId)
    }

    fun redactNodeText(
        rawText: String?,
        isPassword: Boolean,
        hintText: String? = null,
        contentDescription: String? = null,
        viewId: String? = null,
        redactOtpAndPayments: Boolean = true
    ): String {
        if (rawText.isNullOrEmpty()) return ""
        if (isSensitiveNode(isPassword, hintText, contentDescription, viewId)) {
            return "[REDACTED_CREDENTIAL]"
        }
        return if (redactOtpAndPayments) redactText(rawText) else rawText
    }

    fun redactText(input: String): String {
        if (input.isBlank()) return input
        var sanitized = secretTokenPattern.replace(input, "[REDACTED_SECRET]")
        sanitized = otpInlinePattern.replace(sanitized) { match ->
            "${match.groupValues[1]}: [REDACTED_OTP]"
        }
        sanitized = ssnPattern.replace(sanitized, "[REDACTED_PAYMENT]")
        sanitized = cardPattern.replace(sanitized, "[REDACTED_PAYMENT]")
        return sanitized
    }

    /** True when [text] would be changed by [redactText], i.e. it looks like a card number / OTP / SSN / API key. */
    fun looksLikeSecretData(text: String): Boolean = redactText(text) != text
}
