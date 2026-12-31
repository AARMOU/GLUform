package com.gluform.app.assistant

import org.json.JSONObject

/** These are the only provider response fields allowed in diagnostics. No raw values,
 * response excerpts, host, keys, model names, part names, tool arguments or chat. */
internal object AgentReport {
    private val allowedStops = setOf("max_tokens","length","max_output_tokens","end_turn","tool_use",
        "stop_sequence","model_context_window_exceeded","refusal","pause_turn","tool_calls","stop",
        "content_filter","completed","incomplete","failed","cancelled","in_progress")
    private fun number(obj: JSONObject?, key: String): Long? =
        (obj?.opt(key) as? Number)?.toLong()?.takeIf { it in 0L..1_000_000_000L }

    fun provider(format: Protocol, data: JSONObject): String {
        val usage = data.optJSONObject("usage")
        val choice = data.optJSONArray("choices")?.optJSONObject(0)
        val stop = when (format) {
            Protocol.MESSAGES -> data.optString("stop_reason")
            Protocol.CHAT -> choice?.optString("finish_reason")
            Protocol.RESPONSES -> data.optJSONObject("incomplete_details")?.optString("reason")
                ?: data.optString("status")
        }
        val input = number(usage,"input_tokens") ?: number(usage,"prompt_tokens")
        val output = number(usage,"output_tokens") ?: number(usage,"completion_tokens")
        val cached = number(usage,"cache_read_input_tokens") ?: number(usage?.optJSONObject("input_tokens_details"),"cached_tokens")
        val stored = number(usage,"cache_creation_input_tokens")
        val blocks = data.optJSONArray("content") ?: data.optJSONArray("output")
        val tools = if (blocks != null) (0 until blocks.length()).count {
            blocks.optJSONObject(it)?.optString("type") in setOf("tool_use","function_call")
        } else choice?.optJSONObject("message")?.optJSONArray("tool_calls")?.length() ?: 0
        return "stop=${stop?.takeIf { it in allowedStops } ?: "other"} inputTokens=${input ?: -1} " +
            "outputTokens=${output ?: -1} cachedTokens=${cached ?: -1} cacheWriteTokens=${stored ?: -1} toolCalls=$tools"
    }
}
