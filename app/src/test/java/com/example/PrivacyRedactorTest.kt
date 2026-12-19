package com.example

import com.example.security.PrivacyRedactor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PrivacyRedactorTest {

    @Test fun `harmless words that merely contain pin or otp are not sensitive`() {
        for (text in listOf("Shopping cart", "Typing indicator", "Mapping view", "Footprint", "Spinner", "Happiness", "Sleeping mode", "Pink theme", "Notepad", "Hotpot recipes")) {
            assertFalse("'$text' wrongly flagged", PrivacyRedactor.isSensitiveText(text))
        }
        assertFalse(PrivacyRedactor.isSensitiveNode(false, null, null, "com.shop:id/mapping_view"))
        assertFalse(PrivacyRedactor.isSensitiveNode(false, null, "Shipping address", "com.shop:id/shipping_label"))
    }

    @Test fun `credential, OTP and payment concepts are detected in words, phrases, camelCase and snake_case`() {
        for (text in listOf(
            "Password", "OTPCode", "isOTP", "Enter your PIN", "pin code", "Passcode", "Passphrase", "secret key", "et_pwd", "inputPassword",
            "OTP", "One-time code", "one time password", "Verification code", "Security code", "2FA code", "auth_code",
            "Card number", "cardNumberInput", "credit_card", "CVV", "cvc", "Expiration date", "IBAN", "SSN", "Social Security"
        )) {
            assertTrue("'$text' should be flagged", PrivacyRedactor.isSensitiveText(text))
        }
        assertTrue(PrivacyRedactor.isSensitiveNode(true, null, null, null))
        assertTrue(PrivacyRedactor.isSensitiveNode(false, null, null, "com.bank:id/card_number_input"))
    }

    @Test fun `a phrase can never span two different fields`() {
        // "card" in the hint and "number" in the description are NOT the phrase "card number"
        assertFalse(PrivacyRedactor.isSensitiveNode(false, "card", "number", null))
    }

    @Test fun `protected packages include system, password managers, authenticators and wallets`() {
        for (pkg in listOf(
            "com.android.systemui", "com.google.android.permissioncontroller", "com.google.android.gms", "android",
            "com.x8bit.bitwarden", "com.onepassword.android", "com.google.android.apps.authenticator2", "com.authy.authy",
            "com.google.android.apps.walletnfcrel", "COM.ANDROID.SYSTEMUI"
        )) assertTrue("$pkg should be protected", PrivacyRedactor.isProtectedSystemPackage(pkg))
        for (pkg in listOf("com.android.settings", "com.example.app", "com.whatsapp", "", null)) {
            assertFalse("$pkg should NOT be protected", PrivacyRedactor.isProtectedSystemPackage(pkg))
        }
    }

    @Test fun `redactText masks cards, SSNs, OTPs and API keys but leaves ordinary text`() {
        assertTrue(PrivacyRedactor.redactText("Card 4111 1111 1111 1111 exp 12/29").contains("[REDACTED_PAYMENT]"))
        assertEquals("SSN [REDACTED_PAYMENT]", PrivacyRedactor.redactText("SSN 123-45-6789"))
        assertTrue(PrivacyRedactor.redactText("Your code is 482913").contains("[REDACTED_OTP]"))
        assertTrue(PrivacyRedactor.redactText("key sk-abcdefghijklmnopqrstuvwxyz123456").contains("[REDACTED_SECRET]"))
        assertTrue(PrivacyRedactor.redactText("AIzaSyDUMMYDUMMYDUMMYDUMMYDUMMY12345").contains("[REDACTED_SECRET]"))
        assertTrue(PrivacyRedactor.redactText("ghp_abcdefghijklmnopqrstuvwxyz0123456789").contains("[REDACTED_SECRET]"))
        assertEquals("Meet at 5pm, table for 4", PrivacyRedactor.redactText("Meet at 5pm, table for 4"))
        assertTrue(PrivacyRedactor.looksLikeSecretData("4111-1111-1111-1111"))
        assertFalse(PrivacyRedactor.looksLikeSecretData("Hello world"))
    }

    @Test fun `redactNodeText always hides credential fields, and pattern redaction is switchable`() {
        assertEquals("[REDACTED_CREDENTIAL]", PrivacyRedactor.redactNodeText("hunter2", isPassword = true))
        assertEquals("[REDACTED_CREDENTIAL]", PrivacyRedactor.redactNodeText("1234", false, hintText = "PIN", redactOtpAndPayments = false))
        assertEquals("", PrivacyRedactor.redactNodeText(null, true))
        assertEquals("code 123456", PrivacyRedactor.redactNodeText("code 123456", false, redactOtpAndPayments = false))
        assertTrue(PrivacyRedactor.redactNodeText("code 123456", false).contains("[REDACTED_OTP]"))
        assertEquals("Add to cart", PrivacyRedactor.redactNodeText("Add to cart", false, contentDescription = "Shopping bag"))
    }
}
