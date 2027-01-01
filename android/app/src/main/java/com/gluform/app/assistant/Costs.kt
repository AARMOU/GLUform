package com.gluform.app.assistant

import java.io.File
import java.io.FileOutputStream
import java.util.Calendar
import java.util.Locale
import kotlin.math.ceil
import org.json.JSONObject

/** Token counts for one provider request. [exact] is false when the reply was cut off before
 * the provider sent its final count. Those numbers are an estimate and are labelled so. */
internal data class Usage(val input: Long, val cached: Long, val stored: Long, val output: Long, val exact: Boolean = true) {
    companion object {
        fun of(format: Protocol, usage: JSONObject?): Usage? {
            if (usage == null) return null
            fun n(key: String) = (usage.opt(key) as? Number)?.toLong()?.coerceIn(0,1_000_000_000) ?: 0
            if (format == Protocol.MESSAGES) {
                if (!usage.has("input_tokens") && !usage.has("output_tokens")) return null
                return Usage(n("input_tokens"),n("cache_read_input_tokens"),n("cache_creation_input_tokens"),n("output_tokens"))
            }
            val input = if (usage.has("input_tokens")) n("input_tokens") else n("prompt_tokens")
            val output = if (usage.has("output_tokens")) n("output_tokens") else n("completion_tokens")
            val details = usage.optJSONObject("input_tokens_details") ?: usage.optJSONObject("prompt_tokens_details")
            val cached = ((details?.opt("cached_tokens") as? Number)?.toLong() ?: 0).coerceIn(0,input)
            return if (input == 0L && output == 0L) null else Usage(input-cached,cached,0,output)
        }
        /** A request left the phone but no count came back. About four characters per token. */
        fun unseen(requestChars: Int, replyChars: Int = 0) = Usage(requestChars/4L,0,0,replyChars/4L,false)
    }
}

/** US dollars per million tokens. */
internal data class Price(val input: Double, val stored: Double, val cached: Double, val output: Double) {
    fun cost(u: Usage) = (u.input*input + u.stored*stored + u.cached*cached + u.output*output) / 1_000_000
}

/** Anthropic's list prices on [CHECKED]. Other hosts and unknown models show calls only. */
internal object Prices {
    const val CHECKED = "December 31, 2026"
    const val SOURCE = "https://platform.claude.com/docs/en/about-claude/pricing"
    private val table = linkedMapOf(
        "claude-fable-5-2" to Price(8.0,10.0,0.20,40.0),
        "claude-opus-5-6" to Price(4.0,5.0,0.20,20.0),
        "claude-opus-5-5" to Price(4.0,5.0,0.20,20.0),
        "claude-sonnet-5-6" to Price(2.0,2.50,0.10,10.0),
        "claude-sonnet-5-5" to Price(2.0,2.50,0.10,10.0),
        "claude-sonnet-4-6" to Price(3.0,3.75,0.30,15.0),
        "claude-haiku-4-5" to Price(1.0,1.25,0.10,5.0),
        // Its higher tier starts at 100k tokens in one prompt, far above these requests.
        "claude-haiku-5-5" to Price(0.10,0.125,0.01,0.50))

    fun of(host: String, model: String): Price? {
        if (!host.equals("api.anthropic.com",true)) return null
        val id = model.trim().lowercase(Locale.US)
        return table.entries.firstOrNull { id == it.key || Regex(Regex.escape(it.key) + "-\\d{8}").matches(id) }?.value
    }
}

internal object Money {
    fun show(v: Double): String = when {
        v <= 0.0 -> "$0.00"
        v < 0.01 -> "under 1¢"
        else -> String.format(Locale.US,"$%.2f",v)
    }
    fun range(low: Double, high: Double): String {
        val a = show(low); val b = show(high)
        return if (a == b) "about $a" else if (low < 0.01) "up to $b" else "$a–$b"
    }
}

/** What a job has used so far. */
internal data class Spend(val calls: Int = 0, val cost: Double = 0.0, val priced: Boolean = true, val guessed: Int = 0) {
    fun plus(u: Usage, price: Price?) = Spend(calls+1, cost + (price?.cost(u) ?: 0.0), priced && price != null,
        guessed + if (u.exact) 0 else 1)
    fun label(): String {
        val count = "$calls " + if (calls == 1) "call" else "calls"
        if (!priced) return count
        return "${Money.show(cost)} · $count" + if (guessed > 0) " · includes an estimate for $guessed interrupted" else ""
    }
    fun json(): JSONObject = JSONObject().put("calls",calls).put("cost",cost).put("priced",priced).put("guessed",guessed)
    companion object {
        fun from(o: JSONObject?) = if (o == null) Spend() else
            Spend(o.optInt("calls"),o.optDouble("cost",0.0),o.optBoolean("priced",true),o.optInt("guessed"))
    }
}

internal data class Estimate(val callsLow: Int, val callsHigh: Int, val low: Double?, val high: Double?, val basedOn: Int) {
    fun label(): String {
        val calls = when { callsHigh == 1 -> "1 call"; callsLow == callsHigh -> "$callsLow calls"; else -> "$callsLow–$callsHigh calls" }
        return if (low == null || high == null) "About $calls · price unknown for this model"
            else "About $calls · ${Money.range(low,high)}"
    }
    fun json(): JSONObject = JSONObject().put("a",callsLow).put("b",callsHigh).put("n",basedOn)
        .also { if (low != null && high != null) it.put("low",low).put("high",high) }
    companion object {
        fun from(o: JSONObject?) = o?.let { Estimate(it.optInt("a",1),it.optInt("b",1),
            if (it.has("low")) it.getDouble("low") else null, if (it.has("high")) it.getDouble("high") else null, it.optInt("n")) }
    }
}

/**
 * Append-only record of paid calls and finished jobs, kept on this phone. A half-written last
 * line after a crash is ignored. It never holds prompts, part names or keys.
 */
internal class Ledger(private val file: File) {
    data class Done(val model: String, val steps: Int, val calls: Int, val cost: Double)
    data class Totals(val calls: Int, val cost: Double, val guessed: Int, val unpriced: Int) {
        fun label() = "${Money.show(cost)} · $calls calls" + if (unpriced > 0) " · $unpriced without a known price" else ""
    }
    private val rows = ArrayList<JSONObject>()
    private var loaded = false

    private fun load() {
        if (loaded) return
        if (file.isFile) file.forEachLine { line -> runCatching { JSONObject(line) }.getOrNull()?.let { rows.add(it) } }
        loaded = true
    }

    private fun add(row: JSONObject) {
        load()
        rows.add(row)
        file.parentFile?.mkdirs()
        // A torn line from an earlier crash must not swallow this one.
        val torn = file.isFile && file.length() > 0 && java.io.RandomAccessFile(file,"r").use { it.seek(it.length()-1); it.read() != '\n'.code }
        FileOutputStream(file,true).use { out ->
            out.write(((if (torn) "\n" else "") + row + "\n").toByteArray())
            out.fd.sync()
        }
    }

    @Synchronized fun call(job: String, model: String, usage: Usage, price: Price?, now: Long = System.currentTimeMillis()) =
        add(JSONObject().put("t",now).put("job",job).put("model",model).put("in",usage.input).put("cr",usage.cached)
            .put("cw",usage.stored).put("out",usage.output).put("exact",usage.exact)
            .also { if (price != null) it.put("usd",price.cost(usage)) })

    @Synchronized fun finished(job: String, model: String, steps: Int, spend: Spend, now: Long = System.currentTimeMillis()) {
        if (steps > 0 && spend.calls > 0) add(JSONObject().put("t",now).put("done",job).put("model",model)
            .put("steps",steps).put("calls",spend.calls).put("usd",spend.cost))
    }

    @Synchronized fun totals(since: Long = 0): Totals {
        load()
        val calls = rows.filter { it.has("job") && it.optLong("t") >= since }
        return Totals(calls.size,calls.sumOf { it.optDouble("usd",0.0) },calls.count { !it.optBoolean("exact",true) },calls.count { !it.has("usd") })
    }

    fun month(now: Long = System.currentTimeMillis()): Totals {
        val c = Calendar.getInstance().apply {
            timeInMillis = now
            set(Calendar.DAY_OF_MONTH,1); set(Calendar.HOUR_OF_DAY,0); set(Calendar.MINUTE,0); set(Calendar.SECOND,0); set(Calendar.MILLISECOND,0)
        }
        return totals(c.timeInMillis)
    }

    @Synchronized fun history(model: String): List<Done> {
        load()
        // Continuing a finished job records it again. Only the latest total counts.
        return rows.filter { it.has("done") && it.optString("model") == model }.associateBy { it.optString("done") }.values.toList().takeLast(20)
            .map { Done(model,it.optInt("steps"),it.optInt("calls"),it.optDouble("usd",0.0)) }
    }
}

/** An honest range. Starting numbers come from the first two measured jobs, then from the
 * owner's own finished jobs once there are at least three. */
internal object Estimator {
    private val small = Usage(2000,6500,0,700)
    private val large = Usage(3600,6500,0,1600)
    private val first = Usage(0,0,6500,0)

    fun single(price: Price?): Estimate = Estimate(1,1,price?.cost(Usage(1500,0,0,300)),price?.cost(Usage(9000,0,0,2500)),0)
    fun plan(price: Price?): Estimate = Estimate(1,1,price?.cost(Usage(600,0,6500,700)),price?.cost(Usage(3000,0,6500,2500)),0)

    fun build(steps: Int, price: Price?, past: List<Ledger.Done>, pictures: Int = 0): Estimate {
        val n = steps.coerceIn(1,CommandBook.LIMIT)
        var perLow = 0.35; var perHigh = 0.90
        var costLow = price?.cost(small); var costHigh = price?.cost(large)
        val usable = past.filter { it.steps > 0 && it.calls > 0 }
        if (usable.size >= 3) {
            val rates = usable.map { it.calls.toDouble()/it.steps }.sorted()
            perLow = rates.first()*0.9; perHigh = rates.last()*1.15
            if (price != null) {
                val each = usable.map { it.cost/it.calls }.sorted()
                costLow = each.first()*0.9; costHigh = each.last()*1.15
            }
        }
        val low = maxOf(2,ceil(n*perLow).toInt()+1)
        val high = maxOf(low+1,ceil(n*perHigh).toInt()+2)
        // A picture is up to about 1,600 tokens, stored once and then read from the cache.
        val extra = if (price == null) 0.0 else pictures*(price.cost(Usage(0,0,1600,0)))
        val start = price?.cost(first) ?: 0.0
        return Estimate(low,high,costLow?.let { it*low + extra },costHigh?.let { it*high + extra + start },if (usable.size>=3) usable.size else 0)
    }
}
