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
}

internal data class RequestContext(
    val stamp: DesignStamp, val targets: List<Target>, val shareSummary: Boolean,
    val shareSelection: Boolean
) {
    fun isCurrent(design: DesignStamp, picks: List<Target>): Boolean =
        stamp == design && (!shareSelection || targets == picks)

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
        }
        return data
    }
}

internal data class Proposal(
    val context: RequestContext, val descriptions: List<String>, val payload: String
)

/** A single proposal is reviewed as a whole. Only local code can supply body identities. */
internal object CadTools {
    const val NAME = "propose_cad_edits"
    const val DESCRIPTION = "Propose one to six changes for local preview and approval. Use mm. " +
        "Use a target number from this turn only. One edit per existing body. " +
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

    fun schema(): JSONObject {
        val variants = JSONArray()
        for ((op, names) in fields) {
            val properties = JSONObject().put("op", JSONObject().put("type", "string")
                .put("enum", JSONArray().put(op)))
            for (key in names) {
                properties.put(key, if (key == "target") {
                    JSONObject().put("type", "integer").put("minimum", 1).put("maximum", 8)
                } else JSONObject().put("type", "number"))
            }
            variants.put(schema(properties))
        }
        return schema(JSONObject().put("steps", JSONObject().put("type", "array")
            .put("minItems", 1).put("maxItems", 6)
            .put("items", JSONObject().put("anyOf", variants))))
    }

    fun validate(input: JSONObject, context: RequestContext): Proposal {
        require(input.length() == 1 && input.has("steps"))
        require(context.targets.size <= 8 && (context.shareSelection || context.targets.isEmpty()))
        val items = input.getJSONArray("steps")
        require(items.length() in 1..6)
        val accepted = JSONArray()
        val used = mutableSetOf<String>()
        val descriptions = ArrayList<String>()
        for (i in 0 until items.length()) {
            val raw = items.getJSONObject(i)
            val op = raw.get("op") as String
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
                        require(used.add(target.body) && target.kind in setOf("body", "face", "edge"))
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
        val refs = JSONArray()
        context.targets.forEach { refs.put(it.local()) }
        val json = context.stamp.json().put("targets", refs).put("steps", accepted)
        return Proposal(context, descriptions, json.toString())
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
