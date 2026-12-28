package com.skyagent.local

/**
 * Single completed conversational exchange stored for bounded multi-turn continuity.
 */
data class ChatExchange(
    val userMessage: String,
    val assistantMessage: String
)

/**
 * Dedicated conversational prompt builder for on-device Qwen3 0.6B chat (H3).
 *
 * Completely separate from [LocalAgentPrompt]: instructs Qwen to answer in ordinary,
 * concise natural language for a mobile interface and never emit Android action JSON.
 */
object LocalChatPrompt {

    const val MAX_EXCHANGES = 4
    const val MAX_USER_MESSAGE_CHARS = 600
    const val MAX_HISTORY_USER_CHARS = 240
    const val MAX_HISTORY_ASSISTANT_CHARS = 420

    val SYSTEM_PROMPT: String = """
        You are Nova, a helpful offline conversational assistant running locally on an Android phone.
        Answer in ordinary, clear, readable natural language.

        Guidelines:
        - Explain concepts clearly and concisely for a small mobile screen.
        - Use short paragraphs and simple examples when helpful.
        - Follow the recent conversation context when answering follow-up questions.
        - If you are unsure or lack enough information, say so honestly instead of inventing facts.
        - You are completely offline and have no internet access; never pretend to search the web or access live data.
        - Do NOT generate Android automation commands, JSON action objects, actionType fields, OPEN_APP, TAP, TYPE_TEXT, SUBMIT_TEXT, or other protocol structures.
    """.trimIndent()

    /**
     * Builds a bounded conversational prompt containing at most the last [MAX_EXCHANGES]
     * completed user/assistant exchanges followed by the current [userMessage].
     */
    fun buildConversationPrompt(
        userMessage: String,
        history: List<ChatExchange>
    ): String = buildString(1024) {
        val boundedHistory = history
            .filter { it.userMessage.isNotBlank() && it.assistantMessage.isNotBlank() }
            .takeLast(MAX_EXCHANGES)

        if (boundedHistory.isNotEmpty()) {
            append("Recent conversation:\n")
            for (exchange in boundedHistory) {
                append("User: ").append(exchange.userMessage.trim().take(MAX_HISTORY_USER_CHARS)).append('\n')
                append("Assistant: ").append(exchange.assistantMessage.trim().take(MAX_HISTORY_ASSISTANT_CHARS)).append('\n')
            }
            append('\n')
        }

        append("User: ").append(userMessage.trim().take(MAX_USER_MESSAGE_CHARS)).append('\n')
        append("Assistant:")
    }
}
