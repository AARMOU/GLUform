package com.gluform.app.assistant

import java.io.ByteArrayOutputStream
import java.io.InputStream
import org.json.JSONArray
import org.json.JSONObject

/** Provider said the request failed after it had already answered 200. */
internal class StreamError(val payload: JSONObject) : Exception()

/**
 * Rebuilds one complete provider reply from server-sent events. The result has the same
 * shape as a reply without streaming, so ModelApi.response stays the only place that
 * decides whether edits are usable. A stream that ends early never yields a result.
 */
internal class ReplyStream(private val format: Protocol) {
    private class Block(val start: JSONObject) { val text = StringBuilder() }
    private val blocks = sortedMapOf<Int, Block>()
    private val calls = sortedMapOf<Int, JSONObject>()
    private val answer = StringBuilder()
    private val refusal = StringBuilder()
    private var usage = JSONObject()
    private var stop: String? = null
    private var whole: JSONObject? = null

    /** Characters of visible text and tool arguments so far. Thinking is not counted. */
    var written = 0
        private set
    var finished = false
        private set

    private fun add(target: StringBuilder, part: String) {
        written += part.length
        if (written > LIMIT) throw RequestFailure("Response exceeded 1 MiB.")
        target.append(part)
    }

    fun event(data: String) {
        if (finished) return
        if (data.trim() == "[DONE]") {
            if (format == Protocol.CHAT) finished = stop != null
            return
        }
        val item = JSONObject(data)
        if (item.optString("type") == "error" || item.optJSONObject("error") != null) throw StreamError(item)
        when (format) {
            Protocol.MESSAGES -> message(item)
            Protocol.RESPONSES -> output(item)
            Protocol.CHAT -> chunk(item)
        }
    }

    private fun merge(from: JSONObject?) {
        // Counts are cumulative. A later event replaces an earlier number.
        from?.keys()?.forEach { if (!from.isNull(it)) usage.put(it, from.get(it)) }
    }

    private fun message(item: JSONObject) {
        when (item.optString("type")) {
            "message_start" -> merge(item.getJSONObject("message").optJSONObject("usage"))
            "content_block_start" -> {
                val block = Block(item.getJSONObject("content_block"))
                blocks[item.getInt("index")] = block
                add(block.text, block.start.optString("text"))
            }
            "content_block_delta" -> {
                val block = blocks.getValue(item.getInt("index"))
                val delta = item.getJSONObject("delta")
                when (delta.optString("type")) {
                    "text_delta" -> add(block.text, delta.getString("text"))
                    "input_json_delta" -> add(block.text, delta.getString("partial_json"))
                }
            }
            "message_delta" -> {
                merge(item.optJSONObject("usage"))
                val delta = item.getJSONObject("delta")
                if (!delta.isNull("stop_reason")) stop = delta.getString("stop_reason")
            }
            "message_stop" -> finished = stop != null
        }
    }

    private fun output(item: JSONObject) {
        when (item.optString("type")) {
            "response.output_text.delta", "response.function_call_arguments.delta" ->
                written += item.optString("delta").length
            "response.completed", "response.incomplete" -> {
                whole = item.getJSONObject("response")
                finished = true
            }
            "response.failed" -> throw StreamError(item.getJSONObject("response"))
        }
    }

    private fun chunk(item: JSONObject) {
        merge(item.optJSONObject("usage"))
        val choice = item.optJSONArray("choices")?.optJSONObject(0) ?: return
        val delta = choice.optJSONObject("delta")
        if (delta != null) {
            (delta.opt("content") as? String)?.let { add(answer, it) }
            (delta.opt("refusal") as? String)?.let { add(refusal, it) }
            val parts = delta.optJSONArray("tool_calls") ?: JSONArray()
            for (i in 0 until parts.length()) {
                val part = parts.getJSONObject(i)
                val call = calls.getOrPut(part.optInt("index", i)) {
                    JSONObject().put("type", "function").put("function", JSONObject().put("name", "").put("arguments", ""))
                }.getJSONObject("function")
                val function = part.optJSONObject("function") ?: continue
                (function.opt("name") as? String)?.takeIf { it.isNotEmpty() }?.let { call.put("name", it) }
                (function.opt("arguments") as? String)?.let {
                    val joined = StringBuilder(call.getString("arguments"))
                    add(joined, it)
                    call.put("arguments", joined.toString())
                }
            }
        }
        if (!choice.isNull("finish_reason")) stop = choice.optString("finish_reason")
    }

    fun counts(): JSONObject = whole?.optJSONObject("usage") ?: usage

    /** Best count for a reply that never finished. Thinking is not visible, so this can be low. */
    fun partial(requestBytes: Int): Usage {
        val seen = Usage.of(format,counts()) ?: return Usage.unseen(requestBytes,written)
        return seen.copy(output = maxOf(seen.output,written/4L),exact = false)
    }

    /** Some compatible hosts close a Chat Completions stream without [DONE]. The finish
     * reason still proves that the provider completed the reply. */
    fun end(): Boolean {
        if (format == Protocol.CHAT && stop != null) finished = true
        return finished
    }

    fun result(): JSONObject {
        check(finished)
        whole?.let { return it }
        if (format == Protocol.CHAT) {
            val message = JSONObject()
            if (answer.isNotEmpty()) message.put("content", answer.toString())
            if (refusal.isNotEmpty()) message.put("refusal", refusal.toString())
            if (calls.isNotEmpty()) message.put("tool_calls", JSONArray(calls.values.toList()))
            return JSONObject().put("usage", usage).put("choices", JSONArray().put(
                JSONObject().put("finish_reason", stop).put("message", message)))
        }
        val content = JSONArray()
        for (block in blocks.values) {
            val item = JSONObject(block.start.toString())
            when (item.optString("type")) {
                "text" -> item.put("text", block.text.toString())
                // A cut-off reply holds half a JSON object. It is discarded as a whole
                // later, so it must not be parsed or repaired here.
                "tool_use" -> if (stop == "max_tokens") item.put("input", JSONObject())
                    else if (block.text.isNotBlank()) item.put("input", JSONObject(block.text.toString()))
            }
            content.put(item)
        }
        return JSONObject().put("stop_reason", stop).put("usage", usage).put("content", content)
    }

    companion object {
        const val LIMIT = 1024 * 1024
        private const val WIRE_LIMIT = 24L * 1024 * 1024
        private const val LINE_LIMIT = 4 * 1024 * 1024

        /** Reads events until the reply finishes, the stream ends or [step] throws. */
        fun read(source: InputStream, stream: ReplyStream, step: () -> Unit) {
            val input = source.buffered(8192)
            val line = ByteArrayOutputStream()
            val data = StringBuilder()
            var total = 0L
            fun flush() {
                if (data.isNotEmpty()) stream.event(data.toString())
                data.clear()
            }
            fun take() {
                val text = line.toString("UTF-8").removeSuffix("\r")
                line.reset()
                if (text.isEmpty()) flush()
                else if (text.startsWith("data:")) {
                    if (data.isNotEmpty()) data.append('\n')
                    data.append(text.substring(5).removePrefix(" "))
                }
                step()
            }
            while (!stream.finished) {
                val b = input.read()
                if (b == -1) {
                    if (line.size() > 0) take()
                    flush()
                    break
                }
                if (++total > WIRE_LIMIT) throw RequestFailure("Response exceeded the size limit.")
                if (b == '\n'.code) take() else {
                    line.write(b)
                    if (line.size() > LINE_LIMIT) throw RequestFailure("Response exceeded the size limit.")
                }
            }
        }
    }
}
