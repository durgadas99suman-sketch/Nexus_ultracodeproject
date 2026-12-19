package com.example.agent

import com.example.ai.AiChatMessage
import com.example.data.ChatMessageEntity

/**
 * Builds the conversational context for chat mode. Previously every chat message was sent to the model with NO history,
 * so the assistant forgot the previous turn. Automation transcripts and error bubbles are excluded because they are not
 * part of the conversation. Consecutive same-role turns are merged (Gemini rejects non-alternating roles).
 */
object ChatHistoryBuilder {
    const val MAX_MESSAGES = 12
    const val MAX_CHARS_PER_MESSAGE = 2_000
    const val MAX_TOTAL_CHARS = 8_000

    /** [chronological] is oldest -> newest and must NOT include the prompt that is about to be sent. */
    fun build(chronological: List<ChatMessageEntity>): List<AiChatMessage> {
        val usable = ArrayList<AiChatMessage>()
        var skipNextAssistant = false
        for (m in chronological) {
            when (m.role.uppercase()) {
                "USER" -> {
                    if (m.content.startsWith("[AUTOMATION]")) {
                        skipNextAssistant = true
                    } else {
                        skipNextAssistant = false
                        if (m.content.isNotBlank()) {
                            usable += AiChatMessage(AiChatMessage.Role.USER, m.content.take(MAX_CHARS_PER_MESSAGE))
                        }
                    }
                }
                "ASSISTANT" -> {
                    if (skipNextAssistant) {
                        skipNextAssistant = false
                    } else if (!m.isError && m.content.isNotBlank()) {
                        usable += AiChatMessage(AiChatMessage.Role.ASSISTANT, m.content.take(MAX_CHARS_PER_MESSAGE))
                    }
                }
            }
        }

        // Keep the newest messages that fit the budget.
        val window = ArrayDeque<AiChatMessage>()
        var total = 0
        for (m in usable.asReversed()) {
            if (window.size >= MAX_MESSAGES || total + m.content.length > MAX_TOTAL_CHARS) break
            window.addFirst(m)
            total += m.content.length
        }

        // Merge consecutive same-role turns.
        val merged = ArrayList<AiChatMessage>()
        for (m in window) {
            val last = merged.lastOrNull()
            if (last != null && last.role == m.role) {
                merged[merged.lastIndex] = last.copy(content = last.content + "\n\n" + m.content)
            } else {
                merged += m
            }
        }
        // Must start with a user turn and must not end with an unanswered user turn (the new prompt follows).
        while (merged.isNotEmpty() && merged.first().role != AiChatMessage.Role.USER) merged.removeAt(0)
        while (merged.isNotEmpty() && merged.last().role == AiChatMessage.Role.USER) merged.removeAt(merged.lastIndex)
        return merged
    }
}
