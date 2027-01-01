package com.gluform.app.assistant

import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

internal enum class JobKind { NEW, CHANGE, ASK }
internal enum class JobState { PLANNING, PLANNED, RUNNING, PAUSED, READY, APPLIED, ANSWERED }

/** Everything needed to carry on with paid work after Android ends the app. */
internal class Job(
    val id: String, val created: Long, val kind: JobKind, val question: String,
    var info: RequestContext, val context: JSONObject, val past: List<Exchange>, val pictures: List<String>,
    val host: String, val model: String
) {
    val draft = CadDraft()
    var state = JobState.PLANNING
    var plan = ""
    var plannedSteps = 0
    /** The owner's corrections to the plan. They cost nothing and win over the plan. */
    var changes = ""
    var message = ""
    var spend = Spend()
    var estimate: Estimate? = null
    /** Set while a paid request is out. If the app dies, the call is counted on the next start. */
    var calling: Usage? = null
    /** Draft data read from disk, waiting for a free local check. */
    var saved: JSONObject? = null
    var steps = 0
        get() = if (saved == null) draft.size else field

    val title get() = question.lineSequence().first().trim().let { if (it.length > 60) it.take(59) + "…" else it }
    fun request() = buildString {
        append(question)
        if (plan.isNotBlank()) append("\n\nPlan the owner approved. Follow it.\n").append(plan)
        if (changes.isNotBlank()) append("\n\nThe owner's corrections. They replace anything above that differs.\n").append(changes)
    }

    fun json(): JSONObject = JSONObject().put("v",1).put("id",id).put("created",created).put("kind",kind.name)
        .put("state",state.name).put("question",question).put("plan",plan).put("plannedSteps",plannedSteps)
        .put("changes",changes).put("message",message).put("host",host).put("model",model)
        .put("spend",spend.json()).put("estimate",estimate?.json()).put("context",JSONObject(context.toString()))
        .put("past",JSONArray(past.map { JSONObject().put("q",it.prompt).put("a",it.answer) }))
        .put("info",info.local().put("summary",info.shareSummary).put("selection",info.shareSelection).put("automatic",info.automatic))
        .put("draft",saved ?: draft.snapshot()).put("steps",steps)
        .also { o -> calling?.let { o.put("calling",JSONObject().put("in",it.input)) } }

    companion object {
        fun id() = UUID.randomUUID().toString()
        fun from(o: JSONObject, pictures: List<String>): Job {
            require(o.getInt("v") == 1)
            val i = o.getJSONObject("info")
            fun list(a: JSONArray) = (0 until a.length()).map { a.getDouble(it) }
            val picks = i.getJSONArray("targets").let { a -> (0 until a.length()).map { a.getJSONObject(it) } }.map {
                Target(it.getString("kind"),it.getString("body"),it.optInt("index",-1),list(it.getJSONArray("point")),it.optJSONArray("normal")?.let(::list))
            }
            val info = RequestContext(DesignStamp(i.getLong("uid"),i.getLong("revision")),picks,
                i.getBoolean("summary"),i.getBoolean("selection"),i.getBoolean("automatic"))
            val past = o.getJSONArray("past").let { a -> (0 until a.length()).map { a.getJSONObject(it) } }.map { Exchange(it.getString("q"),it.getString("a")) }
            return Job(o.getString("id"),o.getLong("created"),JobKind.valueOf(o.getString("kind")),o.getString("question"),
                info,o.getJSONObject("context"),past,pictures,o.getString("host"),o.getString("model")).apply {
                state = JobState.valueOf(o.getString("state"))
                plan = o.getString("plan"); plannedSteps = o.getInt("plannedSteps"); changes = o.getString("changes")
                message = o.getString("message"); spend = Spend.from(o.optJSONObject("spend")); estimate = Estimate.from(o.optJSONObject("estimate"))
                saved = o.getJSONObject("draft")
                steps = o.optInt("steps")
                calling = o.optJSONObject("calling")?.let { Usage(it.optLong("in"),0,0,0,false) }
            }
        }
    }
}

/** One private folder per job. Only the owner deletes unfinished or unused work. */
internal class JobStore(private val root: File) {
    private val ids = Regex("[a-f0-9-]{36}")
    fun folder(id: String): File { require(ids.matches(id)); return File(root,id) }
    fun folder(job: Job) = folder(job.id)
    /** The design exactly as it was when the job started. */
    fun base(job: Job) = File(folder(job),"base.sc")
    fun copies(job: Job) = OfflineDrafts(File(folder(job),"checked"))

    /** Complete new file first, then an atomic rename. A crash leaves the old or the new version. */
    private fun write(target: File, bytes: ByteArray) {
        check(target.parentFile!!.isDirectory || target.parentFile!!.mkdirs())
        val temp = File(target.parentFile,target.name + ".new")
        FileOutputStream(temp).use { it.write(bytes); it.fd.sync() }
        check(temp.renameTo(target)) { "Could not save the job" }
    }

    @Synchronized fun save(job: Job) {
        job.pictures.forEachIndexed { i, data ->
            val f = File(folder(job),"picture-$i.txt")
            if (!f.isFile) write(f,data.toByteArray())
        }
        write(File(folder(job),"job.json"),job.json().toString().toByteArray())
    }

    @Synchronized fun load(id: String): Job? = runCatching {
        val dir = folder(id)
        val pictures = generateSequence(0) { it + 1 }.map { File(dir,"picture-$it.txt") }.takeWhile { it.isFile }.map { it.readText() }.toList()
        Job.from(JSONObject(File(dir,"job.json").readText()),pictures).also { require(it.id == id) }
    }.getOrNull()

    @Synchronized fun list(): List<Job> = root.listFiles()?.filter { it.isDirectory && ids.matches(it.name) }
        ?.mapNotNull { load(it.name) }?.sortedByDescending { it.created }.orEmpty()

    @Synchronized fun delete(id: String): Boolean = folder(id).let { !it.exists() || it.deleteRecursively() }

    /** Used results only. Planned, paused and ready jobs are never removed here. */
    @Synchronized fun prune(applied: Int = 5, answered: Int = 20) {
        val all = list()
        (all.filter { it.state == JobState.APPLIED }.drop(applied) + all.filter { it.state == JobState.ANSWERED }.drop(answered))
            .forEach { delete(it.id) }
    }
}

/** Reads the plain-text plan. Anything unexpected is still shown to the owner as written. */
internal object PlanText {
    const val INSTRUCTIONS = """
This reply is a PLAN ONLY. Do not call any tool. The owner is new to CAD, so use short everyday words and give sizes in mm.
Write exactly these lines and nothing else:
WHAT: one sentence describing the finished part with its main sizes
STEP: one line for each CAD operation you will send, in order, with its dimensions
GUESS: one line for each size or choice the owner did not give
ASK: only if the part cannot be built sensibly without an answer"""
    data class Plan(val text: String, val steps: Int)
    fun parse(answer: String, fallback: Int = 12): Plan {
        val lines = answer.lines().map { it.trim().trim('*','-','#',' ') }.filter { it.isNotEmpty() }
        val steps = lines.count { it.startsWith("STEP",true) }
        if (steps == 0) return Plan(answer.trim(),fallback)
        var n = 0
        val text = lines.mapNotNull { line ->
            val body = line.substringAfter(':',"").trim()
            when {
                body.isEmpty() -> null
                line.startsWith("WHAT",true) -> body
                line.startsWith("STEP",true) -> "${++n}. $body"
                line.startsWith("GUESS",true) -> "My guess: $body"
                line.startsWith("ASK",true) -> "Question: $body"
                else -> line
            }
        }
        return Plan(text.joinToString("\n"),steps.coerceAtMost(CommandBook.LIMIT))
    }
}
