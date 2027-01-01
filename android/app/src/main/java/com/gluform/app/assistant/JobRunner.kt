package com.gluform.app.assistant

import kotlinx.coroutines.CancellationException
import org.json.JSONObject

/**
 * Sends one request and decides what a failure means. A reply lost halfway may be billed, so
 * it is repeated once. Waiting for a connection costs nothing. Errors that only the owner can
 * fix are never repeated.
 */
internal class Delivery(
    private val attempt: suspend () -> Reply,
    private val online: suspend () -> Boolean,
    private val rest: suspend (Long) -> Unit,
    private val note: (String) -> Unit
) {
    suspend fun run(): Reply {
        var dropped = 0
        var unsent = 0
        var busy = 0
        while (true) {
            try { return attempt() } catch (e: RequestFailure) {
                when (e.kind) {
                    RequestFailure.Kind.DROPPED -> {
                        if (++dropped > 1) throw RequestFailure("The connection dropped twice, so the job is paused. Your checked work is saved.")
                        note("Connection dropped. Trying once more…")
                    }
                    RequestFailure.Kind.UNSENT -> {
                        if (++unsent > 5) throw RequestFailure("Could not reach the provider. Nothing was sent or charged. Your checked work is saved.")
                        note("Waiting for a connection. Nothing is being charged.")
                    }
                    RequestFailure.Kind.BUSY -> {
                        if (++busy > 3) throw e
                        note("The provider is busy. Waiting before trying again…")
                        rest(e.waitMs ?: (10_000L * busy * busy))
                        continue
                    }
                    RequestFailure.Kind.OTHER -> throw e
                }
                if (!online()) throw RequestFailure("No internet connection. The job is paused and your checked work is saved.")
                rest(1500)
            }
        }
    }
}

/** Runs a saved job. It has no Android code, so tests can stop it at any point. */
internal class JobRunner(
    private val store: JobStore,
    private val ledger: Ledger,
    private val book: CommandBook,
    private val price: Price?,
    private val native: suspend (Job, String, String) -> JSONObject,
    /** Sends one request. Must report usage through the callback for every billable attempt. */
    private val send: suspend (body: JSONObject, readOnly: Boolean, round: Int, used: (Usage) -> Unit) -> Reply,
    private val online: suspend () -> Boolean = { true },
    private val rest: suspend (Long) -> Unit = { kotlinx.coroutines.delay(it) },
    private val valid: () -> Boolean = { true },
    private val note: (String) -> Unit = {},
    private val changed: () -> Unit = {},
    private val report: (String, String) -> Unit = { _, _ -> }
) {
    private fun save(job: Job) { store.save(job); changed() }

    /** Counts a request that was out when the app died. Call once after loading a job. */
    fun settle(job: Job) {
        val lost = job.calling ?: return
        job.calling = null
        charge(job,lost)
        store.save(job)
    }

    private fun charge(job: Job, usage: Usage) {
        job.spend = job.spend.plus(usage,price)
        ledger.call(job.id,job.model,usage,price)
    }

    private suspend fun ask(job: Job, service: Provider, body: JSONObject, readOnly: Boolean, round: Int): Reply =
        Delivery(attempt = {
            // On disk before the request leaves, so a killed app still counts it.
            job.calling = Usage.unseen(body.toString().length)
            save(job)
            try {
                send(body,readOnly,round) { usage -> job.calling = null; charge(job,usage) }
            } finally {
                // Still set here means nothing left the phone.
                job.calling = null
                save(job)
            }
        },online,rest,note).run()

    private fun body(job: Job, service: Provider, context: JSONObject, readOnly: Boolean, lookups: Boolean, planning: Boolean = false) =
        ModelApi.request(service,job.past,if (planning) job.question else job.request(),context,job.pictures,readOnly,book,lookups,planning)

    suspend fun plan(job: Job, service: Provider) {
        job.state = JobState.PLANNING
        note("Writing a plan…")
        try {
            val context = JSONObject(job.context.toString()).put("stage_limit",CommandBook.STAGE_LIMIT)
            val reply = ask(job,service,body(job,service,context,false,true,planning=true),false,0)
            val plan = PlanText.parse(reply.answer.ifBlank { "Build the part step by step from your description." })
            job.plan = plan.text
            job.plannedSteps = plan.steps
            job.state = JobState.PLANNED
            job.message = ""
        } catch (e: RequestFailure) {
            job.message = e.display
            throw e
        } finally { save(job) }
    }

    suspend fun answer(job: Job, service: Provider) {
        job.state = JobState.RUNNING
        note("Thinking…")
        try {
            val turn = CadTurn(job.info,book,true,false,valid,{ cmd,data -> native(job,cmd,data) },note,report)
            val outcome = turn.run(job.context) { round,more,input -> ask(job,service,body(job,service,input,true,more),true,round) }
            job.message = outcome.answer
            job.state = JobState.ANSWERED
        } catch (e: RequestFailure) { pause(job,e.display) } catch (e: CancellationException) { pause(job,"Stopped."); throw e }
        finally { save(job) }
    }

    private fun pause(job: Job, why: String) { job.state = JobState.PAUSED; job.message = why }

    private suspend fun recheck(job: Job): Boolean =
        job.draft.retryCheck(job.context,valid) { cmd,data -> native(job,cmd,data) }

    /** Rebuilds the draft of a job read from disk. Free, and it uses every paid reply. */
    suspend fun restore(job: Job): Boolean {
        val saved = job.saved ?: return true
        note("Checking your saved work on this phone…")
        val ok = job.draft.restore(saved,job.info,book,job.context,valid) { cmd,data -> native(job,cmd,data) }
        if (ok) job.saved = null
        save(job)
        return ok
    }

    /** Uses a received stage whose check was interrupted, then closes an open sketch, so that
     * the checked part can be used as it is. Never contacts the model. */
    suspend fun wrapUp(job: Job): Proposal? {
        if (job.draft.interrupted != null) { note("Checking the last reply on this phone…"); recheck(job) }
        if (job.draft.inSketch && job.draft.offerFinishSketch(job.info,book)) recheck(job)
        save(job)
        return job.draft.localReview
    }

    /** Runs until the part is ready, the owner is needed, or the same work keeps failing. */
    suspend fun build(job: Job, service: Provider): Proposal? {
        job.state = JobState.RUNNING
        job.message = ""
        save(job)
        try {
            if (job.draft.interrupted != null) { note("Checking the last reply on this phone…"); recheck(job) }
            val turn = CadTurn(job.info,book,false,true,valid,
                native = { cmd,data ->
                    // The paid reply is saved before its local check, which can be slow.
                    if (cmd == "assistant.stage" && job.draft.interrupted != null) save(job)
                    native(job,cmd,data)
                },progress=note,report=report,checkpoint={ save(job) })
            val outcome = turn.run(job.context,job.draft,CadTurn.UNLIMITED) { round,more,input ->
                ask(job,service,body(job,service,input,false,more),false,round)
            }
            if (outcome.proposal != null) {
                job.state = JobState.READY
                job.message = outcome.answer
                ledger.finished(job.id,job.model,job.draft.size,job.spend)
                return outcome.proposal
            }
            pause(job,outcome.answer)
        } catch (e: RequestFailure) { pause(job,e.display) } catch (e: CancellationException) { pause(job,"Stopped. Your checked work is saved."); throw e }
        finally { save(job) }
        return null
    }
}
