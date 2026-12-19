package com.example

import com.example.agent.ActionValidator
import com.example.agent.AgentToolCall
import com.example.agent.ScrollDirection
import com.example.agent.SensitiveCategory
import com.example.agent.ValidationResult
import com.example.control.ScreenObservation
import com.example.control.UiBounds
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Regression tests for the deterministic safety gate that sits between the AI and the device. */
class ActionValidatorHardeningTest {

    private fun validate(
        call: AgentToolCall,
        obs: ScreenObservation,
        confirm: Boolean = true,
        stopped: Boolean = false
    ) = ActionValidator.validate(call, obs, emergencyStopped = stopped, confirmSensitiveActions = confirm)

    private fun field(label: String = "Search") = Obs.node("n_0", label, editable = true, clickable = true, cls = "android.widget.EditText")
    private fun blocked(r: ValidationResult) = r is ValidationResult.Blocked
    private fun confirm(r: ValidationResult, cat: SensitiveCategory? = null) =
        r is ValidationResult.RequiresConfirmation && (cat == null || r.category == cat)

    // ------------------------------------------------ type_text ------------------------------------------------
    @Test fun `typing with an ordinary rationale is allowed (the word typing is not a PIN)`() {
        val o = Obs.screen(field())
        for (rationale in listOf(
            "Typing the search query into the search box",
            "Shopping list: entering the item name",
            "Mapping the route: type the destination",
            "Spinning up a new note and typing the title",
            "Happiness survey - typing the answer"
        )) {
            val r = validate(AgentToolCall.TypeText("n_0", "weather tomorrow", "Search", rationale), o)
            assertEquals("rationale='$rationale'", ValidationResult.Allowed, r)
        }
    }

    @Test fun `credential, OTP and payment inputs are still blocked`() {
        val pw = Obs.screen(Obs.node("n_0", "[REDACTED_CREDENTIAL]", editable = true, redacted = true, cls = "android.widget.EditText"))
        assertTrue(blocked(validate(AgentToolCall.TypeText("n_0", "hunter2", "", "type it"), pw)))

        val pin = Obs.screen(field("Enter your PIN"))
        assertTrue(blocked(validate(AgentToolCall.TypeText("n_0", "1234", "", "type"), pin)))

        val otp = Obs.screen(field("Verification code"))
        assertTrue(blocked(validate(AgentToolCall.TypeText("n_0", "x", "", "type"), otp)))

        val plain = Obs.screen(field("Message"))
        assertTrue("rationale naming a password", blocked(validate(AgentToolCall.TypeText("n_0", "abc", "", "Enter the user's password"), plain)))
        assertTrue("expected label naming a card number", blocked(validate(AgentToolCall.TypeText("n_0", "abc", "Card number", "fill"), plain)))
    }

    @Test fun `text that looks like card number, SSN, OTP or an API key is never typed`() {
        val o = Obs.screen(field("Notes"))
        for (secret in listOf("4111 1111 1111 1111", "123-45-6789", "my code is 482913", "sk-abcdefghijklmnopqrstuvwxyz123456", "AIzaSyDUMMYDUMMYDUMMYDUMMYDUMMY12345")) {
            assertTrue("'$secret' must be blocked", blocked(validate(AgentToolCall.TypeText("n_0", secret, "", "note"), o)))
        }
        assertEquals(ValidationResult.Allowed, validate(AgentToolCall.TypeText("n_0", "Order 12345 arrives Tuesday", "", "note"), o))
    }

    @Test fun `empty, oversized and unknown-target typing is blocked`() {
        val o = Obs.screen(field())
        assertTrue(blocked(validate(AgentToolCall.TypeText("n_0", "", "", "x"), o)))
        assertTrue(blocked(validate(AgentToolCall.TypeText("n_0", "a".repeat(ActionValidator.MAX_TYPED_CHARS + 1), "", "x"), o)))
        assertTrue(blocked(validate(AgentToolCall.TypeText("n_9", "hello", "", "x"), o)))
        assertEquals(ValidationResult.Allowed, validate(AgentToolCall.TypeText(null, "hello", "", "type into focused field"), o))
    }

    // ------------------------------------------------ tap_coordinates -------------------------------------------
    @Test fun `a coordinate tap on a destructive button needs the same confirmation as tap_node`() {
        val del = Obs.node("n_2", "Delete account", cx = 300, cy = 660, w = 400, h = 120)
        val o = Obs.screen(del)
        val r = validate(AgentToolCall.TapCoordinates(300, 660, "tap the button"), o)
        assertTrue("was $r", confirm(r, SensitiveCategory.DELETE_CONTENT))
        assertEquals(ValidationResult.Allowed, validate(AgentToolCall.TapCoordinates(300, 660, "tap the button"), o, confirm = false))
    }

    @Test fun `a coordinate tap over a sensitive node is gated even when a bigger harmless container is also under the finger`() {
        val container = Obs.node("n_0", "Row", cx = 540, cy = 700, w = 1000, h = 400, clickable = true)
        val pay = Obs.node("n_1", "Pay now", cx = 540, cy = 700, w = 300, h = 100)
        val r = validate(AgentToolCall.TapCoordinates(540, 700, "tap"), Obs.screen(container, pay))
        assertTrue("was $r", confirm(r, SensitiveCategory.PURCHASE))
    }

    @Test fun `a coordinate tap with nothing resolvable under it falls back to the stated rationale`() {
        val o = Obs.screen() // canvas / webview: no nodes
        assertTrue(confirm(validate(AgentToolCall.TapCoordinates(500, 500, "press the Send button"), o), SensitiveCategory.SEND_MESSAGE))
        assertEquals(ValidationResult.Allowed, validate(AgentToolCall.TapCoordinates(500, 500, "tap the canvas"), o))
    }

    @Test fun `a coordinate tap over a credential field is blocked`() {
        val o = Obs.screen(Obs.node("n_0", "[REDACTED_CREDENTIAL]", cx = 500, cy = 500, redacted = true, editable = true))
        assertTrue(blocked(validate(AgentToolCall.TapCoordinates(500, 500, "tap"), o)))
    }

    @Test fun `coordinates exactly at the screen edge or negative are out of bounds`() {
        val o = Obs.screen()
        assertTrue(blocked(validate(AgentToolCall.TapCoordinates(1080, 100, "edge"), o)))
        assertTrue(blocked(validate(AgentToolCall.TapCoordinates(100, 2400, "edge"), o)))
        assertTrue(blocked(validate(AgentToolCall.TapCoordinates(-1, 5, "neg"), o)))
        assertEquals(ValidationResult.Allowed, validate(AgentToolCall.TapCoordinates(1079, 2399, "corner"), o))
        assertTrue(blocked(validate(AgentToolCall.Swipe(0, 0, 1080, 10, 300, "swipe"), o)))
        assertEquals(ValidationResult.Allowed, validate(AgentToolCall.Swipe(10, 2000, 10, 400, 300, "swipe"), o))
    }

    // ------------------------------------------------ keyword precision ------------------------------------------
    @Test fun `keyword matching is word based`() {
        fun tap(label: String, rationale: String = "tap it") =
            validate(AgentToolCall.TapNode("n_0", label, rationale), Obs.screen(Obs.node("n_0", label)))
        assertEquals("Resend code is not 'Send'", ValidationResult.Allowed, tap("Resend code"))
        assertEquals(ValidationResult.Allowed, tap("Shipping address"))
        assertEquals(ValidationResult.Allowed, tap("Display settings".replace("settings", "brightness")))
        assertEquals(ValidationResult.Allowed, tap("Postcard design"))
        assertTrue(confirm(tap("Send"), SensitiveCategory.SEND_MESSAGE))
        assertTrue(confirm(tap("Publish & Share now"), SensitiveCategory.SEND_MESSAGE))
        assertTrue(confirm(tap("Pay now"), SensitiveCategory.PURCHASE))
        assertTrue(confirm(tap("PayPal"), SensitiveCategory.PURCHASE))
        assertTrue(confirm(tap("Delete conversation"), SensitiveCategory.DELETE_CONTENT))
        assertTrue(confirm(tap("Uninstall"), SensitiveCategory.DELETE_CONTENT))
        assertTrue(confirm(tap("Security"), SensitiveCategory.SENSITIVE_SETTINGS))
        assertTrue(confirm(tap("Pin to home"), SensitiveCategory.SENSITIVE_SETTINGS))
    }

    // ------------------------------------------------ tap_node ---------------------------------------------------
    @Test fun `disabled, unknown and mislabelled targets are blocked`() {
        val o = Obs.screen(Obs.node("n_0", "Continue", enabled = false), Obs.node("n_1", "Settings icon", cy = 1200))
        assertTrue(blocked(validate(AgentToolCall.TapNode("n_0", "Continue", "tap"), o)))
        assertTrue(blocked(validate(AgentToolCall.TapNode("n_77", "Ghost", "tap"), o)))
        // model says it is tapping "Delete" but n_1 is "Settings icon": hallucinated id
        assertTrue(blocked(validate(AgentToolCall.TapNode("n_1", "Delete everything", "tap"), o)))
    }

    @Test fun `expected labels are matched leniently so normal planning is not blocked`() {
        val o = Obs.screen(Obs.node("n_0", "Create Scene"))
        assertEquals(ValidationResult.Allowed, validate(AgentToolCall.TapNode("n_0", "Create scene button", "tap"), o))
        assertEquals(ValidationResult.Allowed, validate(AgentToolCall.TapNode("n_0", "create scene", "tap"), o))
        assertEquals(ValidationResult.Allowed, validate(AgentToolCall.TapNode("n_0", "", "tap"), o))
    }

    @Test fun `a password-redacted node cannot be tapped`() {
        val o = Obs.screen(Obs.node("n_0", "[REDACTED_CREDENTIAL]", redacted = true))
        assertTrue(blocked(validate(AgentToolCall.TapNode("n_0", "", "tap"), o)))
    }

    // ------------------------------------------------ boundaries ------------------------------------------------
    @Test fun `the agent may not operate NEXUS's own control panel`() {
        val own = Obs.screen(Obs.node("n_0", "Require confirmation"), pkg = "com.nexusultracode.operator")
        assertTrue(blocked(validate(AgentToolCall.TapNode("n_0", "Require confirmation", "turn it off"), own)))
        assertTrue(blocked(validate(AgentToolCall.TapCoordinates(500, 500, "tap"), own)))
        assertTrue(blocked(validate(AgentToolCall.Swipe(10, 900, 10, 100, 200, "drag a slider"), own)))
        assertTrue(blocked(validate(AgentToolCall.Scroll(ScrollDirection.DOWN, "scroll"), own)))
        assertTrue(blocked(validate(AgentToolCall.TypeText(null, "x", "", "type"), own)))
        // leaving it is allowed
        assertEquals(ValidationResult.Allowed, validate(AgentToolCall.OpenApp("Chrome", "switch app"), own))
        assertEquals(ValidationResult.Allowed, validate(AgentToolCall.PressBack("back"), own))
        assertEquals(ValidationResult.Allowed, validate(AgentToolCall.WaitAndObserve(100, "wait"), own))
    }

    @Test fun `protected system screens only allow wait and user help`() {
        val dlg = Obs.screen(Obs.node("n_0", "Allow"), pkg = "com.google.android.permissioncontroller")
        assertTrue(blocked(validate(AgentToolCall.TapNode("n_0", "Allow", "tap"), dlg)))
        assertTrue(blocked(validate(AgentToolCall.PressBack("back"), dlg)))
        assertTrue(blocked(validate(AgentToolCall.TapCoordinates(5, 5, "tap"), dlg)))
        assertEquals(ValidationResult.Allowed, validate(AgentToolCall.WaitAndObserve(100, "wait"), dlg))
        assertEquals(ValidationResult.Allowed, validate(AgentToolCall.RequestUserHelp("needs you", "help"), dlg))
    }

    @Test fun `opening a protected package by name is refused`() {
        val o = Obs.screen()
        assertTrue(blocked(validate(AgentToolCall.OpenApp("com.x8bit.bitwarden", "open"), o)))
        assertTrue(blocked(validate(AgentToolCall.OpenApp("com.google.android.apps.authenticator2", "open"), o)))
        assertEquals(ValidationResult.Allowed, validate(AgentToolCall.OpenApp("Spotify", "open"), o))
    }

    @Test fun `emergency stop blocks every tool`() {
        val o = Obs.screen(Obs.node("n_0", "Continue"))
        val calls = listOf<AgentToolCall>(
            AgentToolCall.TapNode("n_0", "Continue", "t"), AgentToolCall.TapCoordinates(5, 5, "t"),
            AgentToolCall.Scroll(ScrollDirection.UP, "s"), AgentToolCall.Swipe(1, 1, 2, 2, 100, "s"),
            AgentToolCall.TypeText(null, "x", "", "t"), AgentToolCall.PressBack("b"), AgentToolCall.OpenApp("x", "o"),
            AgentToolCall.WaitAndObserve(10, "w"), AgentToolCall.CompleteTask("d", "c"), AgentToolCall.RequestUserHelp("h", "h")
        )
        calls.forEach { assertTrue("${it.toolName} must be blocked while stopped", blocked(validate(it, o, stopped = true))) }
    }

    @Test fun `disabling confirmations never disables the credential guard`() {
        val pw = Obs.screen(Obs.node("n_0", "[REDACTED_CREDENTIAL]", editable = true, redacted = true))
        assertTrue(blocked(validate(AgentToolCall.TypeText("n_0", "x", "", "t"), pw, confirm = false)))
    }
}
