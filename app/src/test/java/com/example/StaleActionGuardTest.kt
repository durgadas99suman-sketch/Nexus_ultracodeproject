package com.example

import com.example.agent.AgentToolCall
import com.example.agent.ScrollDirection
import com.example.agent.StaleActionGuard
import com.example.agent.StaleActionGuard.Verdict
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StaleActionGuardTest {

    private val tap = AgentToolCall.TapNode("n_1", "Continue", "tap")

    @Test fun `an unchanged screen passes and keeps the node`() {
        val s = Obs.screen(Obs.node("n_0", "Back"), Obs.node("n_1", "Continue", cy = 1200))
        val v = StaleActionGuard.check(tap, s, s)
        assertEquals(Verdict.Fresh(tap), v)
    }

    @Test fun `when the list shifts the call is re-bound to the node's NEW id`() {
        val planned = Obs.screen(Obs.node("n_0", "Back"), Obs.node("n_1", "Continue", cy = 1200))
        val fresh = Obs.screen(Obs.node("n_0", "Banner"), Obs.node("n_1", "Back"), Obs.node("n_2", "Continue", cy = 1210))
        val v = StaleActionGuard.check(tap, planned, fresh) as Verdict.Fresh
        assertEquals("n_2", (v.call as AgentToolCall.TapNode).nodeId)
    }

    @Test fun `a target that moved far away or vanished makes the plan stale`() {
        val planned = Obs.screen(Obs.node("n_1", "Continue", cy = 1200))
        assertTrue(StaleActionGuard.check(tap, planned, Obs.screen(Obs.node("n_1", "Continue", cy = 300))) is Verdict.Stale)
        assertTrue(StaleActionGuard.check(tap, planned, Obs.screen(Obs.node("n_1", "Cancel", cy = 1200))) is Verdict.Stale)
        assertTrue(StaleActionGuard.check(tap, planned, Obs.screen()) is Verdict.Stale)
    }

    @Test fun `the same label at the same place but another widget type is not the same target`() {
        val planned = Obs.screen(Obs.node("n_1", "Continue", cy = 1200, cls = "android.widget.Button"))
        val fresh = Obs.screen(Obs.node("n_1", "Continue", cy = 1200, cls = "android.widget.TextView"))
        assertTrue(StaleActionGuard.check(tap, planned, fresh) is Verdict.Stale)
    }

    @Test fun `duplicates of a label resolve to the one nearest to where it was`() {
        val planned = Obs.screen(Obs.node("n_1", "Delete", cy = 1000))
        val fresh = Obs.screen(Obs.node("n_4", "Delete", cy = 400), Obs.node("n_5", "Delete", cy = 1010))
        val v = StaleActionGuard.check(AgentToolCall.TapNode("n_1", "Delete", "t"), planned, fresh) as Verdict.Fresh
        assertEquals("n_5", (v.call as AgentToolCall.TapNode).nodeId)
    }

    @Test fun `an app switch or a system dialog makes every screen action stale`() {
        val planned = Obs.screen(Obs.node("n_1", "Continue"))
        val dialog = Obs.screen(Obs.node("n_1", "Continue"), pkg = "com.google.android.permissioncontroller")
        for (call in listOf(tap, AgentToolCall.TapCoordinates(500, 500, "t"), AgentToolCall.Scroll(ScrollDirection.DOWN, "s"),
            AgentToolCall.Swipe(1, 1, 5, 5, 100, "s"), AgentToolCall.TypeText("n_1", "x", "", "t"), AgentToolCall.TypeText(null, "x", "", "t"))) {
            assertTrue("${call.toolName} must be stale", StaleActionGuard.check(call, planned, dialog) is Verdict.Stale)
        }
    }

    @Test fun `coordinate gestures go stale only when the window changed`() {
        val a = Obs.screen(Obs.node("n_0", "x"), title = "Inbox")
        assertTrue(StaleActionGuard.check(AgentToolCall.TapCoordinates(5, 5, "t"), a, Obs.screen(Obs.node("n_0", "x"), title = "Compose")) is Verdict.Stale)
        assertTrue(StaleActionGuard.check(AgentToolCall.TapCoordinates(5, 5, "t"), a, Obs.screen(Obs.node("n_9", "y"), title = "inbox")) is Verdict.Fresh)
    }

    @Test fun `a node id the model never saw is an unknown target, not a stale screen`() {
        val s = Obs.screen(Obs.node("n_0", "Back"))
        assertTrue(StaleActionGuard.check(AgentToolCall.TapNode("n_77", "Ghost", "t"), s, s) is Verdict.UnknownTarget)
        assertTrue(StaleActionGuard.check(AgentToolCall.TypeText("n_77", "x", "", "t"), s, s) is Verdict.UnknownTarget)
    }

    @Test fun `tools that do not touch the screen are never stale`() {
        val a = Obs.screen(Obs.node("n_0", "x"))
        val other = Obs.screen(pkg = "com.other")
        for (call in listOf<AgentToolCall>(AgentToolCall.OpenApp("x", "o"), AgentToolCall.WaitAndObserve(1, "w"), AgentToolCall.PressBack("b"),
            AgentToolCall.CompleteTask("d", "c"), AgentToolCall.RequestUserHelp("h", "h"))) {
            assertTrue(StaleActionGuard.check(call, a, other) is Verdict.Fresh)
        }
    }
}
