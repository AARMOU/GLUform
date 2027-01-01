package com.gluform.app.assistant

import java.io.File
import java.nio.file.Files
import java.util.concurrent.CancellationException
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Kills the app at every save, request and local check of a paid job, then resumes it. */
class JobInterruptionTest {
    private class Killed : Error("process ended")
    private val service = Provider(Protocol.MESSAGES,Protocol.MESSAGES.example,"claude-sonnet-5-6","")
    private val price = Prices.of("api.anthropic.com","claude-sonnet-5-6")!!
    private val info = RequestContext(DesignStamp(3,1),listOf(Target("body","Ø part é",-1,emptyList(),null)),false,true)
    private val usage = Usage(2000,6000,0,1000)
    private fun box(n: Int) = JSONObject("""{"op":"box","length":2,"width":2,"height":3,"x":$n,"y":0,"z":0}""")
    private fun stage(vararg n: Int) = Reply("",edits=JSONObject().put("mode","stage").put("note","Box ${n.first()}").put("steps",JSONArray(n.map { box(it) })))
    private fun finish() = Reply("Done",edits=JSONObject("""{"mode":"finish","steps":[],"note":"ready"}"""))
    private fun size(body: String) = JSONObject(body).getJSONObject("plan").getJSONArray("steps").length()
    private fun checked(n: Int) = JSONObject("""{"ok":true,"result":{"before":0,"after":$n,"draft":{"step_count":$n,"sketch_open":false}}}""")
    private fun job() = Job(Job.id(),System.currentTimeMillis(),JobKind.NEW,"Make boxes",info,JSONObject(),listOf(Exchange("a","b")),listOf("AQI="),"api.anthropic.com",service.model)

    /** Answers from the draft it is shown, like a real model, so a resumed job continues correctly. */
    private fun model(body: JSONObject): Reply {
        val messages = body.getJSONArray("messages")
        val text = messages.getJSONObject(messages.length()-1).getJSONArray("content").let { it.getJSONObject(it.length()-1).getString("text") }
        val next = Regex("Start at step (\\d+)").find(text)!!.groupValues[1].toInt()
        return when (next) { 1 -> stage(1,2); 3 -> stage(3); 4 -> stage(4,5,6); else -> finish() }
    }

    private class World(val dir: File) {
        val store = JobStore(File(dir,"jobs"))
        fun ledger() = Ledger(File(dir,"usage.jsonl"))
        var sent = 0
        var events = 0
        var killAt = -1
        /** What is on disk when Android ends the process. Later clean-up code never runs there. */
        val frozen = File(dir.parentFile,dir.name + "-frozen")
        fun tick() { if (++events == killAt) { dir.copyRecursively(frozen); throw Killed() } }
    }

    private fun runner(w: World, ledger: Ledger) = JobRunner(w.store,ledger,CommandBook.EMPTY,price,
        native = { _,_,data -> w.tick(); checked(size(data)).also { w.tick() } },
        send = { body,_,_,used -> w.tick(); w.sent++; w.tick(); val reply = model(body); used(usage); w.tick(); reply },
        rest = {},changed = { w.tick() })

    private fun inTemp(block: (File) -> Unit) {
        val dir = Files.createTempDirectory("jobs").toFile()
        try { block(dir) } finally { dir.deleteRecursively(); File(dir.parentFile,dir.name + "-frozen").deleteRecursively() }
    }

    @Test fun killedAtEveryMomentTheJobStillFinishesAndPaysForAtMostOneCallTwice() {
        var moments = 0
        inTemp { dir ->
            val w = World(dir)
            val j = job()
            val plan = runBlocking { runner(w,w.ledger()).build(j,service) }
            assertEquals(6,plan!!.descriptions.size)
            assertEquals(4,w.sent)
            moments = w.events
        }
        assertTrue("$moments",moments > 20)
        for (at in 1..moments) inTemp { dir ->
            val w = World(dir)
            val original = job()
            w.store.save(original)
            w.killAt = at
            var killed = false
            try { runBlocking { runner(w,w.ledger()).build(original,service) } } catch (_: Killed) { killed = true }
            assertTrue("moment $at",killed)
            // A new process only has the files. The design reopens with a different identity.
            val after = World(w.frozen)
            after.sent = w.sent
            val loaded = after.store.load(original.id)!!
            val books = after.ledger()
            val next = runner(after,books)
            next.settle(loaded)
            loaded.info = loaded.info.copy(stamp=DesignStamp(9,4))
            val plan = runBlocking {
                assertTrue("moment $at",next.restore(loaded))
                if (loaded.state == JobState.READY) loaded.draft.last else next.build(loaded,service)
            }
            assertEquals("moment $at",6,plan!!.descriptions.size)
            assertEquals(DesignStamp(9,4),plan.context.stamp)
            assertEquals("Ø part é",plan.context.targets.single().body)
            val order = JSONObject(plan.payload).getJSONArray("steps").let { a -> (0 until a.length()).map { a.getJSONObject(it).getInt("x") } }
            assertEquals("moment $at",listOf(1,2,3,4,5,6),order)
            assertTrue("moment $at sent ${after.sent}",after.sent <= 5)
            // The cost shown is never less than what was really sent.
            assertTrue("moment $at counted ${books.totals().calls} of ${after.sent}",books.totals().calls >= after.sent)
            assertTrue(books.totals().calls <= after.sent+1)
            assertEquals(listOf("AQI="),loaded.pictures)
        }
    }

    @Test fun aPaidReplyIsSavedBeforeItsSlowLocalCheckAndNotBoughtAgain() = inTemp { dir ->
        val w = World(dir)
        val j = job()
        val first = JobRunner(w.store,w.ledger(),CommandBook.EMPTY,price,native={ _,_,_ -> throw Killed() },
            send={ body,_,_,used -> w.sent++; used(usage); model(body) })
        assertThrows(Killed::class.java) { runBlocking { first.build(j,service) } }
        val loaded = w.store.load(j.id)!!
        val next = runner(w,w.ledger())
        runBlocking { assertTrue(next.restore(loaded)) }
        assertEquals(2,loaded.draft.size)
        assertEquals(1,w.sent)
    }

    @Test fun planIsKeptAndTheOwnersCorrectionsReachTheBuild() = inTemp { dir ->
        val w = World(dir)
        val j = job()
        val bodies = mutableListOf<JSONObject>()
        val r = JobRunner(w.store,w.ledger(),CommandBook.EMPTY,price,native={ _,_,d -> checked(size(d)) },send={ body,_,_,used ->
            bodies.add(body); used(usage)
            if (bodies.size==1) Reply("WHAT: Six boxes\n**STEP: first box 2 mm\nSTEP: second\nGUESS: spacing 1 mm") else model(body)
        })
        runBlocking { r.plan(j,service) }
        assertEquals(JobState.PLANNED,j.state)
        assertEquals(2,j.plannedSteps)
        assertEquals("Six boxes\n1. first box 2 mm\n2. second\nMy guess: spacing 1 mm",w.store.load(j.id)!!.plan)
        j.changes = "Make them 4 mm"
        runBlocking { r.build(j,service) }
        assertTrue(bodies[0].toString().contains("PLAN ONLY"))
        assertTrue(bodies[1].toString().contains("Make them 4 mm") && bodies[1].toString().contains("first box 2 mm"))
        // The build reuses the plan's cached tools and system text.
        assertEquals(bodies[0].getJSONArray("tools").toString(),bodies[1].getJSONArray("tools").toString())
        assertEquals(bodies[0].getJSONArray("system").toString(),bodies[1].getJSONArray("system").toString())
        assertEquals(j.spend.calls,w.ledger().totals().calls)
        assertEquals(j.spend.cost,w.ledger().totals().cost,1e-9)
        // A plan written another way is still shown rather than bought again.
        assertEquals(PlanText.Plan("I would make a cube.",12),PlanText.parse("I would make a cube."))
    }

    @Test fun stoppingAndContinuingKeepsEveryCheckedStep() = inTemp { dir ->
        val w = World(dir)
        val j = job()
        var stop = true
        val r = JobRunner(w.store,w.ledger(),CommandBook.EMPTY,price,native={ _,_,d -> checked(size(d)) },send={ body,_,_,used ->
            w.sent++
            if (w.sent==3 && stop) { used(usage.copy(exact=false)); throw CancellationException() }
            used(usage); model(body)
        })
        assertThrows(CancellationException::class.java) { runBlocking { r.build(j,service) } }
        assertEquals(JobState.PAUSED,w.store.load(j.id)!!.state)
        assertEquals(3,j.draft.size)
        assertEquals(1,j.spend.guessed)
        stop = false
        assertEquals(6,runBlocking { r.build(j,service) }!!.descriptions.size)
        assertEquals(5,w.sent)
    }

    @Test fun droppedCallsRetryOnceAndUnsentCallsWaitForFree() {
        fun failure(kind: RequestFailure.Kind, wait: Long? = null) = RequestFailure("why",kind=kind,waitMs=wait)
        fun run(vararg plan: RequestFailure?, online: Boolean = true): Triple<Int,List<Long>,String?> {
            var tries = 0
            val rests = mutableListOf<Long>()
            val error = try {
                runBlocking { Delivery({ plan.getOrNull(tries++)?.let { throw it }; Reply("ok") },{ online },{ rests.add(it) },{}).run() }
                null
            } catch (e: RequestFailure) { e.display }
            return Triple(tries,rests,error)
        }
        val dropped = failure(RequestFailure.Kind.DROPPED); val unsent = failure(RequestFailure.Kind.UNSENT)
        assertEquals(2 to null,run(dropped).let { it.first to it.third })
        assertEquals(2,run(dropped,dropped).first)
        assertTrue(run(dropped,dropped).third!!.contains("dropped twice"))
        assertEquals(4 to null,run(unsent,unsent,unsent).let { it.first to it.third })
        assertTrue(run(unsent,online=false).third!!.contains("No internet"))
        assertEquals(listOf(7000L),run(failure(RequestFailure.Kind.BUSY,7000)).second)
        assertEquals(4,failure(RequestFailure.Kind.BUSY).let { run(it,it,it,it).first })
        assertEquals(1 to "why",run(failure(RequestFailure.Kind.OTHER)).let { it.first to it.third })
    }

    @Test fun onlyUsedResultsAreEverCleanedUpAndDamagedFoldersAreLeftAlone() = inTemp { dir ->
        val store = JobStore(dir)
        val kept = JobState.entries.associateWith { s -> List(8) { job().also { it.state = s; store.save(it) } } }
        val broken = File(dir,Job.id()).apply { mkdirs(); File(this,"job.json").writeText("{\"v\":1") }
        store.prune(applied=5,answered=2)
        val left = store.list().groupBy { it.state }
        for (s in JobState.entries) assertEquals(s.name,when (s) { JobState.APPLIED -> 5; JobState.ANSWERED -> 2; else -> 8 },left[s]!!.size)
        assertTrue(broken.isDirectory)
        assertThrows(IllegalArgumentException::class.java) { store.folder("../other") }
        assertTrue(store.delete(kept[JobState.PAUSED]!!.first().id))
    }
}
