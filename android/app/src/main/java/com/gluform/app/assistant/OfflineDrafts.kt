package com.gluform.app.assistant

import java.io.File
import java.util.UUID
import org.json.JSONObject

/** A separate, single-slot model recovery store. No conversation, credentials, pictures,
 * plan, target identity or file URI is needed to reopen a checked .sc copy. */
internal class OfflineDrafts(private val dir: File) {
    data class Copy(val file: File, val steps: Int)
    private val names = Regex("""checked-([0-9]+)-([0-9]+)-[a-f0-9-]+\.sc""")

    fun latest(): Copy? = dir.listFiles()?.mapNotNull { file ->
        val match = names.matchEntire(file.name) ?: return@mapNotNull null
        val count = match.groupValues[2].toIntOrNull() ?: return@mapNotNull null
        if (count !in 1..CommandBook.LIMIT || !file.isFile || file.length() <= 0) return@mapNotNull null
        Copy(file,count)
    }?.maxByOrNull { it.file.name }

    fun candidate(): File? = runCatching {
        check(dir.isDirectory || dir.mkdirs())
        File(dir,"writing-${UUID.randomUUID()}.sc")
    }.getOrNull()

    /** Publish from a unique temporary name in the same private directory. A killed
     * process can leave the old file or both complete copies, never a half-written one. */
    fun publish(temp: File, count: Int): Copy? = runCatching {
        require(temp.parentFile == dir && temp.name.startsWith("writing-"))
        require(temp.isFile && temp.length() > 0 && count in 1..CommandBook.LIMIT)
        val old = latest()
        val prior = old?.file?.name?.substringAfter("checked-")?.substringBefore('-')?.toLongOrNull() ?: 0
        val order = maxOf(System.currentTimeMillis(),prior+1)
        val target = File(dir,"checked-$order-$count-${UUID.randomUUID()}.sc")
        check(temp.renameTo(target))
        old?.file?.delete()
        Copy(target,count)
    }.getOrNull()

    /** Run once before the first job of a process. */
    fun cleanInterruptedWrites() {
        val live = latest()?.file
        dir.listFiles()?.forEach {
            if (it.isFile && (it.name.startsWith("writing-") || (it != live && names.matches(it.name)))) it.delete()
        }
    }

    suspend fun check(
        payload: String, valid: () -> Boolean,
        compute: suspend (String,String) -> JSONObject,
        onCopy: (Copy?) -> Unit
    ): JSONObject {
        val input = JSONObject(payload)
        if (input.has("query")) return compute("assistant.stage",payload)
        val temp = candidate()
        try {
            val reply = if (temp != null) {
                val wrapper = JSONObject().put("stage",input).put("destination",temp.absolutePath)
                compute("assistant.checkpoint",wrapper.toString())
            } else compute("assistant.stage",payload)
            val result = reply.optJSONObject("result")
            val facts = result?.optJSONObject("draft")
            if (reply.optBoolean("ok") && result != null && facts != null &&
                !facts.optBoolean("sketch_open",true) && valid()) {
                val n = input.getJSONObject("plan").getJSONArray("steps").length()
                if (n == facts.optInt("step_count")) {
                    onCopy(if (temp != null && result.optBoolean("copy_saved")) publish(temp,n) else null)
                }
            }
            return reply
        } finally { temp?.delete() }
    }
}
