package com.gluform.app.assistant

import org.json.JSONArray
import org.json.JSONObject

/**
 * Memory-only record of successful trials. Provider input never supplies a document
 * stamp or local target IDs. The accumulated plan is validated again on every change.
 */
internal class CadDraft {
    data class Stage(val end: Int, val note: String)
    data class Candidate(val plan: Proposal, val stages: List<Stage>, val staged: Boolean)

    private var stages: List<Stage> = emptyList()
    private var facts = JSONObject()
    private var steps = JSONArray()
    private var checked: Proposal? = null
    private var needsRepair = false
    // Only complete, schema-validated calls survive an interrupted local trial.
    // This candidate is never part of the checked plan until the trial succeeds.
    var interrupted: Candidate? = null
        private set
    var limit = CommandBook.STAGE_LIMIT
        private set
    val count get() = stages.size
    val size get() = steps.length()
    val last get() = checked
    val notes get() = stages.map { it.note }
    val inSketch get() = facts.optBoolean("sketch_open")
    val ready get() = checked != null && !inSketch && !needsRepair
    val progress get() = "$count checked " + (if (count==1) "stage" else "stages") +
        " · $size " + (if (size==1) "step" else "steps")
    val localReview get() = checked?.takeUnless { inSketch }?.let {
        it.copy(effect = "Partial draft · only the checked steps below will be applied. Verify the result.\n" + it.effect)
    }

    private fun stagesJson(list: List<Stage>) = JSONArray(list.map { JSONObject().put("end",it.end).put("note",it.note) })

    /** Checked steps, plus a received stage that still needs its local check. */
    fun snapshot(): JSONObject = JSONObject().put("steps",JSONArray(steps.toString())).put("stages",stagesJson(stages))
        .put("limit",limit).put("repair",needsRepair).also { o ->
            interrupted?.let { o.put("received",JSONObject().put("steps",JSONObject(it.plan.payload).getJSONArray("steps")).put("stages",stagesJson(it.stages))) }
        }

    /** Rebuilds a saved draft by checking it again on this phone. Never contacts the model. */
    suspend fun restore(saved: JSONObject, info: RequestContext, book: CommandBook, context: JSONObject,
                        valid: () -> Boolean, native: suspend (String, String) -> JSONObject): Boolean {
        check(size == 0 && interrupted == null)
        suspend fun part(o: JSONObject): Boolean {
            val notes = o.getJSONArray("stages").let { a -> (0 until a.length()).map { a.getJSONObject(it) } }.map { Stage(it.getInt("end"),it.optString("note")) }
            interrupted = Candidate(CadTools.validate(JSONObject().put("steps",o.getJSONArray("steps")),info,book),notes,true)
            return retryCheck(context,valid,native)
        }
        if (saved.getJSONArray("steps").length() > 0) {
            // The first check clears these, but they still describe what comes next.
            val kept = listOf("retry","requested_references").mapNotNull { k -> context.opt(k)?.let { k to it } }
            if (!part(saved)) return false
            kept.forEach { (k,v) -> context.put(k,v) }
            needsRepair = saved.optBoolean("repair")
        }
        limit = saved.optInt("limit",CommandBook.STAGE_LIMIT).coerceIn(1,CommandBook.STAGE_LIMIT)
        saved.optJSONObject("received")?.let { part(it) }
        return true
    }

    suspend fun trial(candidate: Candidate, run: suspend (Proposal) -> JSONObject): JSONObject {
        interrupted = candidate.takeIf { it.staged }
        val reply = run(candidate.plan)
        if (!reply.optBoolean("ok")) interrupted = null
        return reply
    }

    // A paused, open sketch cannot be applied. Only an explicit local action
    // may append this one command. It must pass the same full native trial.
    fun offerFinishSketch(info: RequestContext, book: CommandBook): Boolean {
        if (!inSketch || interrupted != null || checked?.context != info) return false
        val finish = JSONObject().put("op","cad").put("command","sketch.finish").put("params",JSONObject())
        val request = JSONObject().put("mode","stage").put("steps",JSONArray().put(finish))
            .put("note","User closed the sketch on the phone.")
        interrupted = runCatching { candidate(request,info,book,true) }.getOrNull()
        return interrupted != null
    }

    suspend fun retryCheck(context: JSONObject, valid: () -> Boolean,
                           native: suspend (String, String) -> JSONObject): Boolean {
        val saved = interrupted ?: return false
        if (!valid()) return false
        val response = trial(saved) { plan ->
            native("assistant.stage", JSONObject().put("plan", JSONObject(plan.payload))
                .put("geometry",plan.context.shareSelection).toString())
        }
        if (!valid()) return false
        if (!response.optBoolean("ok")) {
            failed()
            context.put("retry",JSONObject().put("message","Local trial rejected. Correct the next stage."))
            return false
        }
        accept(saved,response.getJSONObject("result"))
        context.remove("requested_references")
        context.remove("retry")
        return true
    }

    fun failed() { needsRepair = true }
    /** Bigger stages again after one that worked. */
    fun grow() { limit = minOf(CommandBook.STAGE_LIMIT,limit*2) }
    fun shorten() { limit = if (limit>2) 2 else 1 }

    fun forProvider(): JSONObject {
        val out = JSONObject().put("facts",facts).put("next_step",size+1)
            .put("remaining_steps",CommandBook.LIMIT-size).put("repair_needed",needsRepair)
        val history = JSONArray()
        var start = 1
        for (stage in stages) {
            history.put(JSONObject().put("first_step",start).put("last_step",stage.end).put("note",stage.note))
            start = stage.end+1
        }
        // Keep new dimensions, program order and global reference numbers within a
        // bounded context. Never serialize the local envelope or native errors.
        val items = ArrayList<JSONObject>()
        var available = if (limit<=2) 6000 else 14000
        for (i in size-1 downTo 0) {
            val step = steps.getJSONObject(i)
            val chars = step.toString().length
            val item = if (chars <= available) {
                available -= chars
                JSONObject(step.toString())
            } else JSONObject().put("op",step.optString("command",step.getString("op"))).put("compact",true)
            items.add(item.put("step_number",i+1))
        }
        return out.put("stages",history).put("program",JSONArray(items.asReversed()))
    }

    fun candidate(input: JSONObject, info: RequestContext, book: CommandBook, agent: Boolean): Candidate {
        val explicit = input.has("mode")
        require(agent || !explicit)
        val action = if (explicit) input.get("mode") as String else "stage"
        require(input.keys().asSequence().all { it=="steps" || (explicit && it in setOf("mode","note")) })
        val keep = when (action) {
            "stage" -> stages
            "revise" -> { require(stages.isNotEmpty()); stages.dropLast(1) }
            "restart" -> emptyList()
            else -> error("Unknown draft operation")
        }
        val next = input.getJSONArray("steps")
        // Some providers omit optional fields even when a schema requests them.
        // A steps-only reply in Auto still has to pass the inspection round.
        val staged = agent
        val maxSteps = if (staged) limit else CommandBook.SINGLE_LIMIT
        require(next.length() in 1..maxSteps)
        val first = keep.lastOrNull()?.end ?: 0
        require(first + next.length() <= CommandBook.LIMIT)
        val merged = JSONArray()
        for (i in 0 until first) merged.put(steps.getJSONObject(i))
        for (i in 0 until next.length()) merged.put(next.getJSONObject(i))
        // A duplicate last stage usually means the model lost track of a successful call.
        if (action == "stage" && stages.isNotEmpty()) {
            val previousStart = stages.getOrNull(stages.lastIndex - 1)?.end ?: 0
            if (size-previousStart == next.length()) {
                require((0 until next.length()).any { steps.get(it+previousStart).toString() != next.get(it).toString() })
            }
        }
        val proposal = CadTools.validate(JSONObject().put("steps",merged),info,book)
        val note = input.optString("note").take(240)
        return Candidate(proposal, keep + Stage(merged.length(),note),staged)
    }

    fun accept(candidate: Candidate, result: JSONObject): Proposal {
        val plan = candidate.plan
        val nextSteps = JSONObject(plan.payload).getJSONArray("steps")
        val state = if (candidate.staged) result.getJSONObject("draft") else JSONObject()
        if (candidate.staged) require(state.getInt("step_count")==nextSteps.length())
        val effect = buildString {
            append("Checked on a temporary design · ${result.getInt("before")} → ${result.getInt("after")} bodies")
            if (result.optInt("removed_count") > 0) append("\nRemoved bodies · ${result.optInt("removed_count")}")
            if (plan.context.targets.isNotEmpty()) {
                append("\n")
                append(plan.context.targets.mapIndexed { i,t -> "#${i+1} ${t.kind} · ${t.body.take(54)}" }.joinToString("   "))
            }
        }
        interrupted = null
        stages = candidate.stages
        steps = nextSteps
        facts = state
        needsRepair = false
        return plan.copy(effect=effect,stageEnds=stages.map { it.end }).also { checked=it }
    }
}
