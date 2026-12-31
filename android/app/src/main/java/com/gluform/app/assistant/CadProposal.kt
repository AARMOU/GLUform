package com.gluform.app.assistant

import com.gluform.app.Pick
import com.gluform.app.engine.Scene
import org.json.JSONArray
import org.json.JSONObject

internal data class DesignStamp(val uid: Long, val revision: Long) {
    fun json(): JSONObject = JSONObject().put("uid", uid).put("revision", revision)
}

// The provider sees numbered picks. Only local code resolves them to body names.
internal data class Target(
    val kind: String, val body: String, val index: Int,
    val point: List<Double>, val normal: List<Double>?
) {
    constructor(p: Pick) : this(p.kind, p.body, p.index, p.point.toList(), p.normal?.toList())
    fun local() = JSONObject().put("kind", kind).put("body", body).put("point", JSONArray(point))
        .also { obj -> normal?.let { obj.put("normal", JSONArray(it)) } }
}

internal data class RequestContext(
    val stamp: DesignStamp, val targets: List<Target>, val shareSummary: Boolean,
    val shareSelection: Boolean, val automatic: Boolean = false
) {
    fun isCurrent(design: DesignStamp, picks: List<Target>): Boolean =
        stamp == design && (!shareSelection || targets == picks)

    fun local() = stamp.json().put("targets", JSONArray(targets.map { it.local() }))

    fun providerContext(scene: Scene, sketchCount: Int, featureCount: Int): JSONObject {
        val data = JSONObject()
        if (shareSummary) {
            data.put("visible_bodies", scene.bodies.size)
                .put("sketch_count", sketchCount).put("feature_count", featureCount)
            scene.bounds()?.let { bounds ->
                data.put("visible_mesh_and_sketch_bounds_mm", JSONArray(bounds.toList()))
            }
        }
        if (shareSelection) {
            val numbers = linkedMapOf<String, Int>()
            val picks = JSONArray()
            for ((i, t) in targets.withIndex()) {
                val body = scene.bodies.singleOrNull { it.name == t.body }
                    ?: error("Pick a visible body again.")
                val entry = JSONObject().put("target", i + 1).put("kind", t.kind)
                    .put("body_number", numbers.getOrPut(t.body) { numbers.size + 1 })
                if (t.kind != "body") entry.put("point_mm", JSONArray(t.point))
                if (t.kind == "face" && t.normal != null) entry.put("normal", JSONArray(t.normal))
                Scene(listOf(body), emptyList()).bounds()?.let { b ->
                    entry.put("mesh_size_mm", JSONArray((0..2).map { b[it + 3] - b[it] }))
                    if (shareSummary) entry.put("mesh_bounds_mm", JSONArray(b.toList()))
                }
                picks.put(entry)
            }
            data.put("selection", picks)
            if (automatic) data.put("sole_visible_body_target", 1)
        }
        return data
    }
}

internal data class Proposal(
    val context: RequestContext, val descriptions: List<String>, val payload: String, val effect: String = "",
    val stageEnds: List<Int> = emptyList()
)

/** A single proposal is reviewed as a whole. Only local code can supply body identities. */
internal object CadTools {
    const val NAME = "propose_cad_edits"
    const val DESCRIPTION = "Propose CAD steps for local checks and user approval. Use mm. " +
        "Use a target number from this turn only. You may reuse targets in consecutive edits. " +
        "Box and sphere use centre XYZ, cylinder uses base XYZ and grows along +Z. " +
        "Move and copy use XYZ offsets. A positive pull raises a face, negative cuts."
    private val fields = linkedMapOf(
        "box" to listOf("length", "width", "height", "x", "y", "z"),
        "cylinder" to listOf("diameter", "height", "x", "y", "z"),
        "sphere" to listOf("diameter", "x", "y", "z"),
        "pull_face" to listOf("target", "distance"),
        "move_body" to listOf("target", "x", "y", "z"),
        "copy_body" to listOf("target", "x", "y", "z"),
        "scale_body" to listOf("target", "factor"),
        "fillet_edge" to listOf("target", "radius"),
        "chamfer_edge" to listOf("target", "distance")
    )

    private fun schema(properties: JSONObject) = JSONObject().put("type", "object")
        .put("properties", properties).put("required", JSONArray(properties.keys().asSequence().toList()))
        .put("additionalProperties", false)

    fun schema(staged: Boolean = false, limit: Int = CommandBook.SINGLE_LIMIT): JSONObject {
        val variants = JSONArray()
        for ((op, names) in fields) {
            val properties = JSONObject().put("op", JSONObject().put("type", "string")
                .put("enum", JSONArray().put(op)))
            for (key in names) {
                properties.put(key, if (key == "target") {
                    JSONObject().put("type", "integer").put("minimum", 1).put("maximum", CommandBook.PICKS)
                } else JSONObject().put("type", "number"))
            }
            variants.put(schema(properties))
        }
        variants.put(schema(JSONObject()
            .put("op", JSONObject().put("type","string").put("enum",JSONArray().put("bore")))
            .put("target", JSONObject().put("type","integer").put("minimum",1).put("maximum",CommandBook.PICKS))
            .put("axis", JSONObject().put("type","string").put("enum",JSONArray(listOf("X","Y","Z"))))
            .put("diameter",JSONObject().put("type","number"))))
        variants.put(schema(JSONObject()
            .put("op", JSONObject().put("type","string").put("enum",JSONArray().put("cad")))
            .put("command", JSONObject().put("type","string").put("description","An exact command ID from the CAD catalog"))
            .put("params", JSONObject().put("type","object").put("additionalProperties",true))))
        val props = JSONObject().put("steps", JSONObject().put("type", "array")
            .put("minItems", if (staged) 0 else 1).put("maxItems", limit)
            .put("items", JSONObject().put("anyOf", variants)))
        if (staged) {
            props.put("mode", JSONObject().put("type","string")
                .put("enum",JSONArray(listOf("stage","revise","restart","finish"))))
            props.put("note", JSONObject().put("type","string").put("maxLength",600)
                .put("description","Brief progress and work remaining, or a summary for finish."))
        }
        return schema(props)
    }

    fun validate(input: JSONObject, context: RequestContext, book: CommandBook = CommandBook.EMPTY): Proposal {
        require(input.length() == 1 && input.has("steps"))
        require(context.targets.size <= CommandBook.PICKS && (context.shareSelection || context.targets.isEmpty()))
        val items = input.getJSONArray("steps")
        require(items.length() in 1..CommandBook.LIMIT)
        val accepted = JSONArray()
        require(input.toString().toByteArray().size <= 196608)
        val descriptions = ArrayList<String>()
        for (i in 0 until items.length()) {
            val raw = items.getJSONObject(i)
            val op = raw.get("op") as String
            if (op == "cad") {
                require(raw.length() == 3)
                val id = raw.get("command") as String
                require(book.has(id))
                val args = raw.getJSONObject("params")
                checkReferences(args, i, context, 0)
                accepted.put(JSONObject().put("op", op).put("command", id).put("params", args))
                val details = args.keys().asSequence().sorted().joinToString(" · ") { key ->
                    val value = args.get(key)
                    "$key = " + if (value is String) JSONObject.quote(value) else value.toString()
                }
                descriptions.add(book.label(id) + " (" + id + ")" + if (details.isBlank()) "" else "\n$details")
                continue
            }
            if (op == "bore") {
                require(raw.length() == 4)
                val index = (raw.get("target") as Number).toDouble()
                require(index == index.toInt().toDouble() && index.toInt() in 1..context.targets.size)
                val axis = raw.get("axis") as String
                val diameter = (raw.get("diameter") as Number).toDouble()
                require(axis in setOf("X","Y","Z") && diameter > 0.0 && diameter <= 100000.0)
                accepted.put(JSONObject().put("op", op).put("target", index.toInt()).put("axis",axis).put("diameter",diameter))
                descriptions.add("Drill Ø${diameter.toString().removeSuffix(".0")} mm through #${index.toInt()} along $axis, centered on body bounds")
                continue
            }
            val keys = fields.getValue(op)
            require(raw.length() == keys.size + 1)
            val step = JSONObject().put("op", op)
            for (key in keys) {
                val n = (raw.get(key) as Number).toDouble()
                require(n.isFinite() && kotlin.math.abs(n) <= 100_000)
                when (key) {
                    "target" -> {
                        require(n == n.toInt().toDouble())
                        val target = context.targets[n.toInt() - 1]
                        require(target.kind in setOf("body", "face", "edge"))
                        if (op == "pull_face") require(target.kind == "face")
                        if (op.endsWith("_edge")) require(target.kind == "edge")
                        step.put(key, n.toInt())
                        continue
                    }
                    "x", "y", "z" -> Unit
                    "factor" -> require(n > 0 && n <= 100 && n != 1.0)
                    "distance" -> require(if (op == "pull_face") n != 0.0 else n > 0)
                    else -> require(n > 0)
                }
                step.put(key, n)
            }
            if (op == "copy_body" || op == "move_body") {
                require(listOf("x", "y", "z").any { step.getDouble(it) != 0.0 })
            }
            accepted.put(step)
            descriptions.add(describe(step, context))
        }
        val json = context.local().put("steps", accepted)
        return Proposal(context, descriptions, json.toString())
    }

    private fun checkReferences(value: Any, previous: Int, context: RequestContext, depth: Int) {
        require(depth <= 14)
        when (value) {
            is JSONObject -> value.keys().asSequence().forEach { key ->
                require(key.length in 1..128 && key.none { it.isISOControl() })
                checkReferences(value.get(key), previous, context, depth + 1)
            }
            is JSONArray -> for (i in 0 until value.length()) checkReferences(value.get(i), previous, context, depth + 1)
            is Number -> require(value.toDouble().isFinite() && kotlin.math.abs(value.toDouble()) <= 1e9)
            is String -> {
                require(value.length <= 2048 && "://" !in value && "../" !in value)
                if (!value.startsWith("@")) return
                val parts = value.drop(1).split('.')
                if (parts.first() == "step") {
                    require(parts.size >= 3 && parts[1].toInt() in 1..previous)
                } else {
                    require(parts.size == 2)
                    val t = context.targets[parts.first().toInt() - 1]
                    require(when (parts[1]) {
                        "body" -> true
                        "point" -> t.kind in setOf("face","edge","vertex")
                        "normal" -> t.kind == "face" && t.normal != null
                        else -> false
                    })
                }
            }
        }
    }

    // Describe the actual, validated numbers. Never use provider prose as a confirmation label.
    private fun describe(s: JSONObject, context: RequestContext): String {
        fun n(key: String) = s.getDouble(key).toString().removeSuffix(".0")
        fun xyz() = "(${n("x")}, ${n("y")}, ${n("z")}) mm"
        fun target(): String {
            val id = s.getInt("target")
            val t = context.targets[id - 1]
            val body = t.body.filterNot(Char::isISOControl).take(60)
            return "#$id · $body"
        }
        return when (s.getString("op")) {
            "box" -> "New box ${n("length")} × ${n("width")} × ${n("height")} mm, center ${xyz()}"
            "sphere" -> "New sphere Ø${n("diameter")} mm, center ${xyz()}"
            "cylinder" -> "New cylinder Ø${n("diameter")} × ${n("height")} mm, base ${xyz()} along +Z"
            "pull_face" -> "Press / Pull face ${target()} by ${n("distance")} mm"
            "move_body" -> "Move body ${target()} by ${xyz()}"
            "copy_body" -> "Copy body ${target()} with offset ${xyz()}"
            "scale_body" -> "Scale body ${target()} by ${n("factor")}×"
            "fillet_edge" -> "Fillet edge ${target()} to radius ${n("radius")} mm"
            "chamfer_edge" -> "Chamfer edge ${target()} by ${n("distance")} mm"
            else -> error("Unknown operation")
        }
    }
}
