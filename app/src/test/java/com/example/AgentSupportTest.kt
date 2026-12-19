package com.example

import com.example.agent.AutomationPreflight
import com.example.agent.ChatHistoryBuilder
import com.example.ai.AiChatMessage
import com.example.control.AppMatcher
import com.example.control.AppMatcher.Candidate
import com.example.control.ScreenObservation
import com.example.data.ChatMessageEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentSupportTest {

    // ------------------------------------------------ AppMatcher ------------------------------------------------
    private val apps = listOf(
        Candidate("Maps.me", "com.mapswithme"), Candidate("Google Maps Go", "com.google.android.apps.mapslite"),
        Candidate("Maps", "com.google.android.apps.maps"), Candidate("Gmail", "com.google.android.gm"),
        Candidate("Mail", "com.android.email"), Candidate("Chrome", "com.android.chrome")
    )

    @Test fun `exact label beats prefix beats word beats substring, deterministically`() {
        assertEquals("com.google.android.apps.maps", AppMatcher.rank("maps", apps).first().packageName)
        assertEquals("com.android.email", AppMatcher.rank("Mail", apps).first().packageName) // not Gmail (substring)
        assertEquals("com.google.android.apps.mapslite", AppMatcher.rank("maps go", apps).first().packageName)
        assertEquals("com.android.chrome", AppMatcher.rank("com.android.chrome", apps).first().packageName)
        assertTrue(AppMatcher.rank("nonexistent", apps).isEmpty())
        assertTrue(AppMatcher.rank("  ", apps).isEmpty())
        assertEquals(AppMatcher.rank("map", apps), AppMatcher.rank("map", apps.reversed()))
    }

    // ------------------------------------------------ chat history -----------------------------------------------
    private fun m(role: String, text: String, error: Boolean = false) = ChatMessageEntity(role = role, content = text, isError = error)

    @Test fun `history keeps real conversation turns and drops automation transcripts and errors`() {
        val h = ChatHistoryBuilder.build(listOf(
            m("USER", "hello"), m("ASSISTANT", "hi"),
            m("USER", "[AUTOMATION] open settings"), m("ASSISTANT", "• thinking…\n✔ done"),
            m("USER", "and now?"), m("ASSISTANT", "boom", error = true),
            m("USER", "again?"), m("ASSISTANT", "sure")
        ))
        assertEquals(listOf("hello", "hi", "and now?\n\nagain?", "sure"), h.map { it.content })
        assertEquals(AiChatMessage.Role.USER, h.first().role)
    }

    @Test fun `history never ends with an unanswered user turn and never starts with an assistant turn`() {
        val h = ChatHistoryBuilder.build(listOf(m("ASSISTANT", "stray"), m("USER", "q1"), m("ASSISTANT", "a1"), m("USER", "q2 (no answer yet)")))
        assertEquals(listOf("q1", "a1"), h.map { it.content })
        assertTrue(ChatHistoryBuilder.build(emptyList()).isEmpty())
    }

    @Test fun `history respects message and size budgets keeping the newest`() {
        val many = (1..40).flatMap { listOf(m("USER", "q$it"), m("ASSISTANT", "a$it")) }
        val h = ChatHistoryBuilder.build(many)
        assertTrue(h.size <= ChatHistoryBuilder.MAX_MESSAGES)
        assertEquals("a40", h.last().content)
        val huge = ChatHistoryBuilder.build(listOf(m("USER", "x".repeat(50_000)), m("ASSISTANT", "y".repeat(50_000))))
        assertTrue(huge.sumOf { it.content.length } <= ChatHistoryBuilder.MAX_TOTAL_CHARS)
    }

    // ------------------------------------------------ prompt text ----------------------------------------------
    @Test fun `observation text is sanitised - single line, length capped, no forged tags`() {
        val o = Obs.screen(Obs.node("n_0", "line1\nline2 <b>bold</b> " + "z".repeat(300)))
        val text = o.toCompactPromptText()
        val nodeLine = text.lines().first { it.contains("[n_0]") }
        assertFalse(nodeLine.contains("<b>"))
        assertTrue(nodeLine.length < 400)
        assertTrue(nodeLine.contains("line1 line2"))
    }

    @Test fun `when more nodes exist than fit, interactive ones are listed first and ids stay valid`() {
        val nodes = (0 until 80).map { i ->
            if (i % 10 == 0) Obs.node("n_$i", "Button $i", cy = 100 + i * 20) else Obs.node("n_$i", "Label $i", clickable = false, cy = 100 + i * 20)
        }
        val o = ScreenObservation("p", "t", 1080, 2400, nodes)
        val ids = o.selectNodesForPrompt(48).map { it.nodeId }
        assertEquals(48, ids.size)
        (0 until 80 step 10).forEach { assertTrue("interactive n_$it must be included", "n_$it" in ids) }
        assertEquals(ids.sortedBy { it.removePrefix("n_").toInt() }, ids) // original order preserved
    }

    @Test fun `protected screens produce a fixed message instead of content`() {
        val o = ScreenObservation("com.android.systemui", "x", 1, 1, listOf(Obs.node("n_0", "secret")), isProtectedBlocked = true)
        assertFalse(o.toCompactPromptText().contains("secret"))
        assertTrue(o.toCompactPromptText().startsWith("PROTECTED SCREEN"))
    }

    // ------------------------------------------------ preflight ------------------------------------------------
    @Test fun `live tasks need accessibility, a key, and a stop control that stays reachable`() {
        fun check(a11y: Boolean = true, needsKey: Boolean = true, hasKey: Boolean = true, notif: Boolean = true, overlay: Boolean = false) =
            AutomationPreflight.check(a11y, needsKey, hasKey, "Gemini", notif, overlay)
        assertNull(check())
        assertNull("overlay alone is enough", check(notif = false, overlay = true))
        assertNull("local server needs no key", check(needsKey = false, hasKey = false))
        assertNotNull(check(a11y = false))
        assertNotNull(check(hasKey = false))
        val msg = check(notif = false, overlay = false)
        assertNotNull(msg)
        assertTrue(msg!!.contains("Emergency Stop"))
    }
}
