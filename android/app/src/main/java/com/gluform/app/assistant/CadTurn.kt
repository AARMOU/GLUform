package com.gluform.app.assistant

import org.json.JSONArray
import org.json.JSONObject

internal data class TurnResult(val answer: String, val proposal: Proposal?, val calls: Int)

/** Collect command docs and geometry on demand. Every provider call is for the same
 * request, with the same sharing settings. Only the user's Apply callback can commit. */
internal class CadTurn(
    private val info: RequestContext,
    private val book: CommandBook,
    private val readOnly: Boolean,
    private val allowFollowups: Boolean,
    private val valid: () -> Boolean,
    private val native: suspend (String, String) -> JSONObject,
    private val progress: (String) -> Unit
) {
    private fun checkCurrent() {
        if (!valid()) throw RequestFailure("Design or selection changed. Send again with the current picks.")
    }

    private suspend fun geometry(index: Int, kind: String, offset: Int): JSONObject {
        checkCurrent()
        val data = info.local().put("target", index).put("kind", kind).put("offset", offset)
        val result = native("assistant.geometry", data.toString())
        checkCurrent()
        return result.optJSONObject("result") ?: JSONObject().put("unavailable", true)
    }

    private fun effect(result: JSONObject): String {
        val before = result.getInt("before")
        val after = result.getInt("after")
        return buildString {
            append("Checked on a temporary design · $before → $after bodies")
            if (result.optInt("removed_count") > 0) append("\nRemoved bodies · ${result.optInt("removed_count")}")
            if (info.targets.isNotEmpty()) {
                append("\n")
                append(info.targets.mapIndexed { i,t -> "#${i+1} ${t.kind} · ${t.body.take(54)}" }.joinToString("   "))
            }
        }
    }

    suspend fun run(context: JSONObject, ask: suspend (Int, Boolean, JSONObject) -> Reply): TurnResult {
        val rounds = if (allowFollowups && !readOnly) CommandBook.MAX_CALLS else 1
        val notes = JSONArray()
        if (readOnly && info.shareSummary && info.shareSelection && info.targets.size == 1) {
            progress("Measuring the selected body…")
            context.put("measurement",geometry(1,"measure",0))
        }
        for (round in 1..rounds) {
            checkCurrent()
            val more = round < rounds
            val reply = ask(round, more, context)
            checkCurrent()
            if (reply.lookup != null) {
                if (readOnly || !more) throw RequestFailure("Lookup limit reached. No changes applied.")
                val ref = try { Lookup.parse(reply.lookup,info) } catch (_: Exception) {
                    throw RequestFailure("The model requested an unavailable reference. Pick the part and try again.")
                }
                progress("Checking CAD tools and geometry…")
                val answer = JSONObject().put("command_help",book.describe(ref.names))
                if (ref.kind != null && ref.target != null) {
                    answer.put("target",ref.target).put(ref.kind,geometry(ref.target,ref.kind,ref.offset))
                }
                notes.put(answer)
                context.put("requested_references",notes)
                continue
            }
            val edits = reply.edits ?: return TurnResult(reply.answer, null, round)
            if (readOnly) throw RequestFailure("Read only is on. No changes applied.")
            progress("Testing proposed changes on a temporary model…")
            val plan = try { CadTools.validate(edits,info,book) } catch (_: Exception) { null }
            val test = plan?.let { native("assistant.check",it.payload) }
            checkCurrent()
            if (plan != null && test != null && test.optBoolean("ok")) {
                return TurnResult(reply.answer,plan.copy(effect = effect(test.getJSONObject("result"))),round)
            }
            val error = test?.optString("error").orEmpty()
            if (!more) throw RequestFailure(if (error.isNotBlank()) "No changes applied. " + error.take(240)
                else "Invalid CAD request. Check the selections and requested dimensions.")
            // Never forward raw native errors or expanded local names to the provider.
            val failed = Regex("^Step ([0-9]+)").find(error)?.groupValues?.get(1)?.toIntOrNull()
            val steps = edits.optJSONArray("steps")
            val names = if (steps != null) (0 until minOf(steps.length(),CommandBook.LIMIT)).mapNotNull { i ->
                steps.optJSONObject(i)?.optString("command")?.takeIf { book.has(it) }
            } else emptyList()
            context.put("retry", JSONObject()
                .put("message", if (plan == null) "Invalid commands, arguments or pick references. Correct the entire proposal."
                    else "The local CAD trial failed. Nothing committed. Correct the entire proposal or ask for missing input.")
                .put("failed_step",failed ?: JSONObject.NULL)
                .put("previous_proposal",edits.toString().take(12000))
                .put("command_help",book.describe(names)))
            progress("Requesting a correction…")
        }
        throw RequestFailure("Reached the request limit. No changes applied.")
    }
}
