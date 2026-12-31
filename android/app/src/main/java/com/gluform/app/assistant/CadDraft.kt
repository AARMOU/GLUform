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
    var limit = CommandBook.STAGE_LIMIT
        private set
    val count get() = stages.size
    val size get() = steps.length()
    val last get() = checked
    val inSketch get() = facts.optBoolean("sketch_open")
    val ready get() = checked != null && !inSketch && !needsRepair
    val progress get() = "$count checked stages · $size steps"

    fun failed() { needsRepair = true }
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
        stages = candidate.stages
        steps = nextSteps
        facts = state
        needsRepair = false
        return plan.copy(effect=effect,stageEnds=stages.map { it.end }).also { checked=it }
    }
}
