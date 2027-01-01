package com.gluform.app.assistant

import org.json.JSONArray
import org.json.JSONObject

internal data class TurnResult(
    val answer: String, val proposal: Proposal?, val calls: Int, val paused: Boolean = false
)

/** Each provider request sees the latest checked draft, never an unvalidated suffix.
 * The native callback is restricted to queries and temporary trials. */
internal class CadTurn(
    private val info: RequestContext,
    private val book: CommandBook,
    private val readOnly: Boolean,
    private val allowFollowups: Boolean,
    private val valid: () -> Boolean,
    private val native: suspend (String, String) -> JSONObject,
    private val progress: (String) -> Unit,
    private val report: (String,String) -> Unit = {_,_ ->},
    /** Everything known so far is worth saving. */
    private val checkpoint: () -> Unit = {}
) {
    companion object {
        /** An approved job runs until it is finished or stuck, not until a set number of calls. */
        const val UNLIMITED = Int.MAX_VALUE
        const val FAILURES = 3
        const val NO_PROGRESS = 8
        const val LOOKUPS = 4
    }
    private fun checkCurrent() {
        if (!valid()) throw RequestFailure("Design or selection changed. Send again with the current picks.")
    }

    private fun envelope(plan: Proposal) =
        JSONObject().put("plan",JSONObject(plan.payload)).put("geometry",info.shareSelection)

    private suspend fun geometry(last: Proposal?, ref: Lookup): JSONObject {
        checkCurrent()
        val query = JSONObject().put("kind",ref.kind).put("offset",ref.offset)
        val result = if (last != null) {
            query.put("ref",ref.bodyRef ?: "@${ref.target}.body")
            native("assistant.stage",envelope(last).put("query",query).toString())
        } else {
            if (ref.target == null) return JSONObject().put("unavailable",true)
            val data = info.local().put("target",ref.target).put("kind",ref.kind).put("offset",ref.offset)
            native("assistant.geometry",data.toString())
        }
        checkCurrent()
        return result.optJSONObject("result") ?: JSONObject().put("unavailable",true)
    }

    private suspend fun lookup(reply: Reply, draft: CadDraft, context: JSONObject) {
        val requests = listOfNotNull(reply.lookup) + reply.extraLookups
        val refs = requests.map { Lookup.parse(it,info) }
        val notes = context.optJSONArray("requested_references") ?: JSONArray()
        for (ref in refs) {
            val answer = JSONObject().put("command_help",book.describe(ref.names))
            if (ref.kind != null) {
                answer.put("target",ref.target).put("body_ref",ref.bodyRef)
                    .put(ref.kind,geometry(draft.last,ref))
            }
            notes.put(answer)
            while (notes.length() > 4 || (notes.length() > 1 && notes.toString().length > 36000)) notes.remove(0)
        }
        context.put("requested_references",notes)
    }

    // Only send a fixed diagnostic category and model-authored arguments back.
    // Native errors may contain local names or paths.
    private fun diagnostic(test: JSONObject?, input: JSONObject): JSONObject {
        val error = test?.optString("error").orEmpty()
        val failed = Regex("^Step ([0-9]+)").find(error)?.groupValues?.get(1)?.toIntOrNull()
        val items = input.optJSONArray("steps")
        val names = if (items != null) (0 until minOf(items.length(),CommandBook.SINGLE_LIMIT)).mapNotNull { i ->
            items.optJSONObject(i)?.optString("command")?.takeIf { book.has(it) }
        } else emptyList()
        val reason = when {
            test == null -> "Check the mode, step limit, parameters, duplicate steps and reference numbers."
            error.contains("sketch.finish") -> "Close the open sketch, then retry."
            error.contains("profile",true) -> "Check for a closed, non-overlapping sketch profile and correct sketch reference."
            error.contains("intersect",true) || error.contains("touch",true) ->
                "Check that the tool overlaps the target in all three coordinates."
            error.contains("Reference",true) || error.contains("not found",true) ->
                "Use existing pick or draft references. Check the global step numbers."
            else -> "Check geometry and arguments. Use command help or try a simpler construction."
        }
        return JSONObject().put("message","Trial rejected. Last checked draft unchanged. Retry only this stage.")
            .put("guidance",reason)
            .put("failed_step",failed ?: JSONObject.NULL)
            .put("previous_proposal",input.toString().take(8000))
            .put("command_help",book.describe(names))
    }

    // Only split a COMPLETE, validated batch after the CAD engine identifies
    // a later bad step. Re-check its prefix independently on a fresh scratch copy.
    // Never try to parse or keep fragments of truncated JSON.
    private suspend fun isolate(draft: CadDraft, edits: JSONObject, advice: JSONObject): Int {
        if (edits.optString("mode","stage")!="stage") return 0
        val ops = edits.optJSONArray("steps") ?: return 0
        val take = advice.optInt("failed_step") - draft.size - 1
        if (take !in 1 until ops.length()) return 0
        val prefix = JSONArray()
        val rest = JSONArray()
        for (i in 0 until ops.length()) (if (i<take) prefix else rest).put(ops.getJSONObject(i))
        val input = JSONObject().put("mode","stage").put("steps",prefix).put("note","Checked prefix. Repair next operation.")
        val part = try { draft.candidate(input,info,book,true) } catch (_: Exception) { return 0 }
        checkCurrent()
        val probe = draft.trial(part) { native("assistant.stage",envelope(it).toString()) }
        checkCurrent()
        if (!probe.optBoolean("ok")) return 0
        draft.accept(part,probe.getJSONObject("result"))
        advice.remove("previous_proposal")
        advice.put("message","The prefix is now in the draft. Repair only the first remaining step. Subsequent steps still need separate checks.")
            .put("remaining",rest.toString().take(4000))
        return take
    }

    suspend fun run(context: JSONObject, draft: CadDraft = CadDraft(),
                    budget: Int = UNLIMITED,
                    ask: suspend (Int, Boolean, JSONObject) -> Reply): TurnResult {
        val agent = allowFollowups && !readOnly
        require(budget >= 1)
        // A single paid continuation is still a staged job, including its original
        // references. It cannot make another provider request, even for repairs.
        val rounds = if (agent) budget else 1
        check(draft.interrupted == null)
        var failures = 0
        var cutoffs = 0
        var idle = 0
        var lookups = 0
        var furthest = draft.size
        var lastReason = "Request limit reached."
        if (readOnly && info.shareSummary && info.shareSelection && info.targets.size == 1) {
            progress("Measuring the selected body…")
            context.put("measurement",geometry(null,Lookup(emptyList(),1,"measure",0)))
        }
        fun pause(reason: String, round: Int): TurnResult {
            report("ai.pause","round=$round stages=${draft.count} steps=${draft.size} cutoffs=$cutoffs")
            if (draft.count == 0 && !(agent && cutoffs>=2)) throw RequestFailure(reason)
            return TurnResult(reason,null,round,true)
        }
        for (round in 1..rounds) {
            checkCurrent()
            // Protects against paying for the same work over and over. It is not a cost limit.
            if (draft.size > furthest) { furthest = draft.size; idle = 0 }
            if (agent && failures >= FAILURES) return pause("Stuck: the same step failed $FAILURES times. $lastReason",round-1)
            if (agent && idle >= NO_PROGRESS) return pause("Stuck: $NO_PROGRESS calls in a row added nothing new.",round-1)
            idle++
            val more = round < rounds && cutoffs==0 && lookups < LOOKUPS
            report("ai.round","round=$round stages=${draft.count} steps=${draft.size} stageLimit=${draft.limit} sketchOpen=${draft.inSketch}")
            if (agent) {
                context.put("stage_limit",draft.limit)
                if (rounds != UNLIMITED) context.put("requests_left_including_this",rounds-round+1)
                if (draft.count > 0) context.put("draft",draft.forProvider())
            }
            val reply = try { ask(round,more,context) } catch (e: RequestFailure) {
                checkCurrent()
                if (e.repair == null) return pause(e.display,round)
                if (e.shorter) draft.shorten()
                if (e.truncated) {
                    cutoffs++
                    // Re-send a compact checkpoint and drop old lookup pages.
                    context.remove("requested_references")
                }
                context.put("retry",JSONObject().put("message",e.repair))
                failures++
                report("ai.retry","round=$round failures=$failures cutoffs=$cutoffs stageLimit=${draft.limit}")
                if (cutoffs>=2) return pause("Two replies reached the output limit without progress. Automatic retries stopped. Continue will request one step.",round)
                if (round==rounds) return pause(e.display,round)
                checkpoint()
                lastReason = e.display
                progress(if (e.shorter) "Retrying with fewer steps…" else "Retrying a single tool call…")
                continue
            }
            checkCurrent()
            if (readOnly && (reply.edits != null || reply.lookup != null))
                throw RequestFailure("Read only is on. No changes applied.")
            if (reply.lookup != null) {
                lookups++
                if (!more) {
                    // The lookup tool stays advertised so the cached prompt remains valid.
                    failures++
                    lastReason = "Lookup limit reached. No changes applied."
                    context.put("retry",JSONObject().put("message","No lookups are available. Send the next CAD step or ask a question."))
                    if (round==rounds) return pause(lastReason,round)
                    continue
                }
                progress("Checking CAD tools and geometry…")
                try {
                    lookup(reply,draft,context)
                } catch (_: ClassCastException) {
                    context.put("retry",JSONObject().put("message","Use an array of command IDs and an integer target."))
                } catch (_: IllegalArgumentException) {
                    context.put("retry",JSONObject().put("message","Use only valid references to shared bodies or look up commands without a target."))
                } catch (_: org.json.JSONException) {
                    context.put("retry",JSONObject().put("message","Invalid lookup. Send commands as an array of IDs."))
                }
                checkCurrent()
                checkpoint()
                continue
            }
            lookups = 0
            val edits = reply.edits ?: return TurnResult(reply.answer,null,round,draft.count>0)
            val finish = agent && edits.optString("mode") == "finish"
            if (finish && edits.optJSONArray("steps")?.length()==0 && draft.ready &&
                edits.keys().asSequence().all { it in setOf("steps","mode","note") }) {
                report("ai.review","round=$round stages=${draft.count} steps=${draft.size}")
                val message = reply.answer.ifBlank { edits.optString("note").take(600) }
                return TurnResult(message,draft.last,round)
            }
            progress("Checking stage ${draft.count+1} on a temporary design…")
            val candidate = try { draft.candidate(edits,info,book,agent) } catch (_: Exception) { null }
            val trial = candidate?.let {
                if (it.staged) draft.trial(it) { plan -> native("assistant.stage",envelope(plan).toString()) }
                else native("assistant.check",it.plan.payload)
            }
            checkCurrent()
            if (candidate != null && trial != null && trial.optBoolean("ok")) {
                val plan = draft.accept(candidate,trial.getJSONObject("result"))
                report("ai.stage","round=$round state=checked stages=${draft.count} steps=${draft.size}")
                if (!candidate.staged) return TurnResult(reply.answer,plan,round)
                cutoffs = 0
                failures = 0
                draft.grow()
                lastReason = "Request limit reached. Continue to inspect or finish the draft."
                context.remove("retry")
                // Geometry from the previous version is stale.
                context.remove("requested_references")
                checkpoint()
                progress("${draft.progress} · inspecting geometry…")
                continue
            }
            failures++
            val advice = diagnostic(trial,edits)
            val retained = if (candidate?.staged==true && trial!=null) isolate(draft,edits,advice) else 0
            if (retained>0) {
                context.remove("requested_references")
                cutoffs=0
                failures=0
                draft.shorten()
            }
            if (!finish) draft.failed()
            report("ai.stage","round=$round state=rejected failedStep=${advice.optInt("failed_step",-1)} retained=$retained steps=${draft.size}")
            lastReason = if (finish) {
                when {
                    draft.inSketch -> "The sketch is still open. Add sketch.finish before finishing."
                    !draft.ready -> "A checked stage is required. Correct any failed stage before finishing."
                    else -> "Finish requires an empty list of steps."
                }
            } else {
                val step = advice.optInt("failed_step")
                val label = if (step > 0) "Step $step failed. " else "The stage could not be built. "
                label + advice.getString("guidance")
            }
            // Keep correction context on the final attempt too, so Continue knows
            // exactly which stage to repair. Only sanitized text enters chat history.
            context.put("retry",if (finish) JSONObject().put("message",lastReason) else advice)
            checkpoint()
            if (round==rounds) return pause(lastReason,round)
            progress("Keeping checked work and correcting this stage…")
        }
        return pause(lastReason,rounds)
    }
}
