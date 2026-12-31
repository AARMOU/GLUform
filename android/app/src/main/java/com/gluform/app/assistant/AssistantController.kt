package com.gluform.app.assistant

import android.content.Context
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.gluform.app.Cad
import com.gluform.app.Diagnostics
import com.gluform.app.engine.Scene
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.json.JSONArray
import java.io.File

internal data class ChatEntry(val question: String, val answer: String, val result: String = "",
                              val usedImage: Boolean = false, val outcome: String = "", val calls: Int = 1)

/** Main-thread state. Each document and provider gets its own ephemeral conversation. */
internal class AssistantController(context: Context, private val scope: CoroutineScope) {
    private class Session(
        val info: RequestContext, val question: String, val context: JSONObject,
        val pictures: List<String>, val past: List<Exchange>, val model: CadDraft = CadDraft()
    ) {
        var copy: OfflineDrafts.Copy? = null
        var copyFailed = false
        var logged = false
        var attempts = 0
    }
    private var active: Session? = null
    private var checkpoint by mutableStateOf<Session?>(null)
    val paused get() = checkpoint != null
    val previewPlan get() = pending ?: checkpoint?.model?.let { if (it.inSketch) null else it.last }
    val resumeLabel get() = checkpoint?.let {
        when {
            it.info.stamp != Cad.design -> "Design changed. Use the separate .sc copy if available."
            !current(it.info) -> "Restore the original picks to continue or save a copy."
            else -> it.model.progress + (if (it.model.inSketch) " · sketch open" else "")
        }
    }.orEmpty()
    var resumeAuto by mutableStateOf(false)
    val requestBudget get() = if (allowFollowups && !readOnly && (!paused || resumeAuto)) CommandBook.MAX_CALLS else 1
    val retryAvailable get() = checkpoint?.model?.interrupted != null
    val openSketch get() = checkpoint?.model?.inSketch == true
    val canRetry get() = !working && canUseDesign && checkpoint?.let { current(it.info) } == true
    val partialReview get() = paused && pending != null
    val copyFailed get() = checkpoint?.copyFailed == true

    private val app = context.applicationContext
    private val storage = ProviderStore(app)
    private val copies = OfflineDrafts(File(app.noBackupFilesDir,"checked-draft-v1"))
    private var reviewCopy: OfflineDrafts.Copy? = null
    var offlineCopy by mutableStateOf<OfflineDrafts.Copy?>(null)
        private set
    val thisDraftCopy get() = offlineCopy != null && (checkpoint?.copy == offlineCopy || reviewCopy == offlineCopy)
    private var loaded = false
    private var uid by mutableStateOf(-1L)
    private var serial = 0L
    private var request: ModelCall? = null
    private var job: Job? = null
    private var photo by mutableStateOf<String?>(null)
    private var undoAt by mutableStateOf<DesignStamp?>(null)
    val canUndo get() = !paused && undoAt == Cad.design && Cad.canUndo && Cad.busy == 0 && !working && pending == null
    val hasPhoto get() = photo != null
    var provider by mutableStateOf<Provider?>(null)
        private set
    var remembered by mutableStateOf(false)
        private set
    var visible by mutableStateOf(false)
    var setup by mutableStateOf(false)
    var settingsBusy by mutableStateOf(false)
        private set
    var settingsError by mutableStateOf("")
    var settingsNote by mutableStateOf("")
    var draft by mutableStateOf("")
    var shareSummary by mutableStateOf(false)
    var shareSelection by mutableStateOf(true)
    var shareView by mutableStateOf(false)
    var readOnly by mutableStateOf(false)
    var allowFollowups by mutableStateOf(true)
    val automatic get() = shareSelection && Cad.selection.isEmpty() && Cad.scene.bodies.size == 1
    var historyEnabled by mutableStateOf(true)
    var status by mutableStateOf("")
        private set
    var working by mutableStateOf(false)
        private set
    var pending by mutableStateOf<Proposal?>(null)
        private set
    var preview by mutableStateOf<Scene?>(null)
    val entries = mutableStateListOf<ChatEntry>()
    val canStop get() = working && job != null
    val designBlocker get() = when {
        uid < 0L || uid != Cad.design.uid -> "The design is opening."
        Cad.busy > 0 -> "CAD is busy. Review and Continue unlock when it finishes."
        Cad.sketch != null || Cad.form != null -> "Hide AI and close the open tool first."
        else -> null
    }
    val canUseDesign get() = designBlocker == null
    val canSend get() = provider != null && !settingsBusy && !working && pending == null &&
        !retryAvailable && (checkpoint?.let { current(it.info) } ?: draft.isNotBlank()) && canUseDesign &&
        (!shareSelection || Cad.selection.size <= CommandBook.PICKS)

    fun show() {
        visible = true
        designChanged(Cad.design.uid)
        if (loaded) return
        loaded = true
        settingsBusy = true
        scope.launch {
            try {
                offlineCopy = withContext(Dispatchers.IO) {
                    if (!CadWorker.phone.occupied) copies.cleanInterruptedWrites()
                    copies.latest()
                }
                provider = withContext(Dispatchers.IO) { storage.read() }
                remembered = provider != null
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                settingsError = "The saved connection could not be unlocked. Forget it or enter a key again."
            } finally {
                settingsBusy = false
                if (provider == null && visible && offlineCopy == null) setup = true
            }
        }
    }

    fun configure(config: Provider?, remember: Boolean) {
        if (working || settingsBusy) return
        settingsBusy = true
        settingsError = ""
        scope.launch {
            try {
                withContext(Dispatchers.IO) { storage.save(if (remember) config else null) }
                clear()
                provider = config
                remembered = config != null && remember
                setup = false
                status = if (config == null) "Connection removed." else "Ready. Sending a message contacts this provider."
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { settingsError = "Could not update secure storage. Your connection was not changed." }
            finally { settingsBusy = false }
        }
    }

    /** Tries the values typed in Settings without saving them. One small paid request. */
    fun testConnection(config: Provider) {
        if (working || settingsBusy) return
        settingsBusy = true
        settingsError = ""
        settingsNote = "Testing…"
        scope.launch {
            try {
                val call = ModelCall(Diagnostics::event,idleMs = 45_000,totalMs = 90_000)
                withContext(Dispatchers.IO) { call.test(config) }
                settingsNote = "Connected. The key, model, output limit and tool support work. Tap Use provider."
            } catch (e: CancellationException) { throw e }
            catch (e: RequestFailure) { settingsNote = ""; settingsError = e.display }
            catch (_: Exception) { settingsNote = ""; settingsError = "The test could not run." }
            finally { settingsBusy = false }
        }
    }

    fun designChanged(next: Long) {
        if (uid == next) return
        clear()
        uid = next
    }

    fun clear() {
        stop()
        checkpoint = null
        resumeAuto = false
        reviewCopy = null
        entries.clear()
        draft = ""
        status = ""
        shareView = false
        shareSummary = false
        photo = null
        pending = null
        preview = null
        undoAt = null
    }

    private fun preserve() {
        active?.takeIf { (it.model.count>0 || it.model.interrupted != null) && it.info.stamp.uid == Cad.design.uid }?.let {
            checkpoint = it
            resumeAuto = false
            if (!it.logged) {
                // A timeout outside CadTurn still owns a chat row. Recovery must
                // never overwrite a previous job's Apply or Undo receipt.
                if (entries.size >= 48) entries.removeAt(0)
                entries.add(ChatEntry(it.question,"Paused before completion.",usedImage=it.pictures.isNotEmpty(),calls=it.attempts))
                it.logged = true
            }
            draft = ""
            photo = null
            shareView = false
        }
    }

    private fun removeCopy(item: OfflineDrafts.Copy?) {
        if (item == null || item != offlineCopy) return
        if (item.file.delete() || !item.file.exists()) offlineCopy = null
        else status = "Could not remove the offline copy."
    }

    fun forgetCopy() {
        if (!working && !thisDraftCopy) removeCopy(offlineCopy)
    }

    fun exportCopy(name: String, to: Uri) {
        val item = offlineCopy?.takeIf { it.file.name == name && !working }
        if (item == null) {
            // The picker has already created an empty file. Say so instead of returning quietly.
            status = "The checked copy was not ready. Nothing was saved, so the new file is empty. Tap Save .sc copy again."
            return
        }
        val id = ++serial
        working = true
        status = "Saving the checked design locally…"
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    com.gluform.app.DocumentTransfer.send(item.file,
                        { app.contentResolver.openOutputStream(to,"wt") },{ app.contentResolver.openInputStream(to) })
                }
                if (id == serial) status = "Saved a separate .sc design. Open it from File. No model call."
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { if (id == serial) status = "Could not export. Your offline copy is still available." }
            finally { if (id == serial) working = false }
        }
    }

    private suspend fun checkStage(session: Session, id: Long, command: String, payload: String): JSONObject {
        val worker = CadWorker.phone
        if (command != "assistant.stage") return worker.query(command,payload)
        return copies.check(payload,{ id == serial && current(session.info) },worker::query) { saved ->
            session.copyFailed = saved == null
            if (saved != null) {
                session.copy = saved
                offlineCopy = saved
            }
            Diagnostics.event("ai.copy","saved=${saved!=null} steps=${saved?.steps ?: 0}")
        }
    }

    fun retryLocal(closeSketch: Boolean = false) {
        val session = checkpoint ?: return
        if (!canRetry || pending != null) return
        if (closeSketch) {
            if (!session.model.offerFinishSketch(session.info,Cad.book)) {
                status = "Could not close this sketch locally. Your draft stays open."
                return
            }
        } else if (!retryAvailable) return
        val id = ++serial
        working = true
        status = if (closeSketch) "Checking sketch closure…" else "Checking received steps again on this phone…"
        job = scope.launch {
            try {
                val ok = session.model.retryCheck(session.context,
                    { id == serial && current(session.info) && canUseDesign },
                    { cmd,data -> checkStage(session,id,cmd,data) })
                if (id == serial) status = if (ok) "Local check passed. No model call."
                    else "The trial did not pass. Earlier checked steps are unchanged."
            } catch (e: CancellationException) { throw e }
            catch (e: RequestFailure) { if (id == serial) status = e.display }
            catch (_: Exception) { if (id == serial) status = "Check interrupted. No model call." }
            finally { if (id == serial) { working = false; job = null } }
        }
    }

    fun reviewChecked() {
        val session = checkpoint ?: return
        val partial = session.model.localReview ?: return
        if (pending != null || !fresh(partial)) return
        pending = partial
        reviewCopy = session.copy
        status = "Local review. Back keeps the job paused. Apply ends this job."
    }

    fun discard() {
        if (working || pending != null) return
        removeCopy(checkpoint?.copy)
        checkpoint = null
        resumeAuto = false
        draft = ""
        status = "Draft discarded. No changes applied."
    }

    fun stop() {
        if (working) Diagnostics.event("ai.stop","stages=${active?.model?.count ?: 0}")
        preserve()
        active = null
        serial++
        request?.stop()
        request = null
        job?.cancel()
        job = null
        working = false
        status = "Stopped. No changes applied."
    }

    fun dispose() {
        stop()
        preview = null
        photo = null
        provider = null
        checkpoint = null
    }

    fun reference(uri: Uri?) {
        if (working || pending != null) return
        if (uri == null) { photo = null; return }
        val id = ++serial
        working = true
        status = "Preparing photo…"
        job = scope.launch {
            try {
                val value = withContext(Dispatchers.IO) { Attachments.reference(app.contentResolver, uri) }
                if (id == serial) { photo = value; status = "Reference photo ready to send." }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                if (id == serial) status = "Choose a PNG, JPEG or WebP under 16 MiB."
            } finally { if (id == serial) { working = false; job = null } }
        }
    }

    private fun targets(): List<Target> {
        if (automatic) return listOf(Target("body", Cad.scene.bodies.single().name, -1, emptyList(), null))
        return Cad.selection.map { Target(it) }
    }
    private fun current(context: RequestContext) = context.isCurrent(Cad.design, targets())
    fun fresh(p: Proposal) = current(p.context) && canUseDesign && !working

    fun send() {
        val service = provider ?: return
        if (!canSend) return
        if (CadWorker.phone.occupied) {
            status = "A previous CAD check is still stopping. Wait before sending again."
            return
        }
        val saved = checkpoint
        val budget = requestBudget
        val addition = draft.trim()
        val question = saved?.question ?: addition
        val info = saved?.info ?: RequestContext(Cad.design, if (shareSelection) targets() else emptyList(), shareSummary, shareSelection, automatic)
        val scene = Cad.scene
        val multi = allowFollowups
        val book = Cad.book
        val document = Cad.doc
        val sketches = Cad.doc.optJSONArray("sketches")?.length() ?: 0
        val features = Cad.doc.optJSONArray("timeline")?.length() ?: 0
        val read = readOnly
        val includeView = shareView
        val image = photo
        val past = if (!historyEnabled) emptyList() else entries.takeLast(6).map {
            Exchange(it.question, listOf(it.answer, it.outcome).filter(String::isNotBlank).joinToString("\n"))
        }
        val id = ++serial
        val traceId = System.nanoTime()
        val report: (String,String) -> Unit = { event, data -> Diagnostics.event(event,"turn=$traceId $data") }
        var step = ""
        val call = ModelCall(report,progress = { note ->
            scope.launch { if (id == serial && working && step.isNotEmpty()) status = "$step $note" }
        })
        report("ai.turn.begin","budget=$budget resume=${saved!=null} readOnly=$read")
        request = call
        working = true
        status = if (includeView) "Capturing the CAD view…" else "Preparing request…"
        job = scope.launch {
            try {
                val pictures = saved?.pictures?.toMutableList() ?: mutableListOf<String>()
                if (includeView) pictures.add(Attachments.view(checkNotNull(Cad.viewport)))
                if (image != null) pictures.add(image)
                val context = saved?.context ?: withContext(Dispatchers.Default) {
                    val data = info.providerContext(scene, sketches, features)
                    if (info.shareSummary) {
                        for (name in listOf("timeline","sketches")) {
                            val source = document.optJSONArray(name) ?: continue
                            val recent = org.json.JSONArray()
                            for (i in maxOf(0,source.length()-50) until source.length()) {
                                val item = source.optJSONObject(i) ?: continue
                                val brief = JSONObject()
                                for (key in listOf("id","type","suppressed","profiles","curves","dof")) {
                                    val value = item.opt(key)
                                    if (value is Number || value is Boolean || (key == "type" && value is String)) {
                                        brief.put(key,value)
                                    }
                                }
                                recent.put(brief)
                            }
                            data.put(name,recent)
                        }
                    }
                    data
                }
                val session = saved ?: Session(info,question,context,pictures,past)
                if (saved != null && addition.isNotBlank()) {
                    val details = context.optJSONArray("user_clarifications") ?: JSONArray()
                    details.put(addition)
                    if (details.length() > 6) details.remove(0)
                    context.put("user_clarifications",details)
                }
                active = session
                session.logged = false
                session.attempts = 0
                val turn = CadTurn(info,book,read,multi,
                    valid = { id == serial && isActive && current(info) && canUseDesign },
                    native = { command, payload -> checkStage(session,id,command,payload) },
                    progress = { if (id == serial) status = it },report=report)
                // Check the 12 minute budget between paid calls. Give a reply
                // already in flight time to arrive and finish its local check.
                val deadline = System.nanoTime() + 720_000_000_000L
                // One last call may still be streaming when the budget ends.
                val grace = ModelCall.CALL_MS + 180_000L
                val outcome = withTimeout(if (multi && !read) 720_000L + grace else grace) {
                    turn.run(context,session.model,budget,{ System.nanoTime() - deadline < 0 }) { round, more, input ->
                        val checked = if (session.model.count > 0) " · ${session.model.progress}" else ""
                        step = "Request $round of $budget$checked · ${service.uri.host}"
                        status = "$step…"
                        val body = withContext(Dispatchers.Default) {
                            ModelApi.request(service,session.past,question,input,pictures,read,book,more)
                        }
                        if (id != serial || !current(info) || !canUseDesign) throw RequestFailure("The model or picks changed. Send again.")
                        session.attempts = round
                        try {
                            withContext(Dispatchers.IO) { call.send(service,body,read,round) }
                        } finally { step = "" }
                    }
                }
                if (id != serial || !isActive || !current(info)) return@launch
                val proposal = outcome.proposal
                report("ai.turn.end","requests=${outcome.calls} paused=${outcome.paused} review=${proposal!=null} steps=${session.model.size}")
                if (entries.size >= 48) entries.removeAt(0)
                pending = proposal
                reviewCopy = if (proposal != null) session.copy else null
                checkpoint = session.takeIf { outcome.paused }
                resumeAuto = false
                session.logged = true
                val sent = if (saved == null) question else addition.ifBlank { "Continue the draft" }
                entries.add(ChatEntry(sent, outcome.answer, usedImage = pictures.isNotEmpty(), calls = outcome.calls))
                draft = ""
                photo = null
                shareView = false
                status = when {
                    outcome.paused && outcome.answer.contains("timed out",ignoreCase=true) -> "Timed out. No automatic retry."
                    outcome.paused -> "Paused. Nothing has been applied."
                    proposal != null -> ""
                    else -> "Reply only. No design changes."
                }
            } catch (_: TimeoutCancellationException) {
                call.stop()
                report("ai.turn.timeout","budget=$budget")
                if (id == serial) status = "Job time limit reached. No automatic retry. Nothing applied."
            } catch (e: CancellationException) { throw e }
            catch (e: RequestFailure) { if (id == serial) status = e.display }
            catch (_: Exception) { if (id == serial) status = "Could not finish the request. Check the view, picks and connection." }
            finally {
                if (id == serial) {
                    if (pending == null) preserve()
                    active = null
                    request = null
                    working = false
                    job = null
                }
            }
        }
    }

    private fun record(label: String, outcome: String = label) {
        if (entries.isNotEmpty()) entries[entries.lastIndex] = entries.last().copy(result = label, outcome = outcome)
    }

    fun deny() {
        if (working || pending == null) return
        preview = null
        pending = null
        if (paused) {
            status = "Draft still paused."
        } else {
            removeCopy(reviewCopy)
            record("Declined. No changes applied.")
            status = ""
        }
        reviewCopy = null
    }

    fun inspect() {
        val plan = previewPlan ?: return
        if (!fresh(plan)) return
        val id = ++serial
        status = "Preparing a temporary model…"
        working = true
        job = scope.launch {
            try {
                val temp = CadWorker.phone.preview(plan.payload)
                if (id != serial) return@launch
                preview = temp.takeIf { current(plan.context) && (it.bodies.isNotEmpty() || it.sketches.isNotEmpty()) }
                status = if (preview == null) "Preview unavailable. Your design is unchanged." else ""
            } catch (e: CancellationException) { throw e }
            catch (e: RequestFailure) { if (id == serial) status = e.display }
            catch (_: Exception) { if (id == serial) status = "Could not preview these edits." }
            finally { if (id == serial) { job = null; working = false } }
        }
    }

    fun apply() {
        val plan = pending ?: return
        if (!fresh(plan)) return
        val id = ++serial
        preview = null
        working = true
        status = "Preparing approved edits…"
        job = scope.launch {
            var submitted = false
            try {
                val ticket = CadWorker.phone.prepare(plan.payload)
                if (serial != id || !current(plan.context) || !canUseDesign || !Cad.foreground) {
                    CadWorker.phone.discard(ticket)
                    if (serial == id) status = "Nothing applied. Return to the unchanged design to apply."
                    return@launch
                }
                // From here the normal edit queue owns the commit. It will check the stamp again.
                job = null
                commit(ticket,id,plan)
                submitted = true
            } catch (e: CancellationException) { throw e }
            catch (e: RequestFailure) { if (id == serial) status = e.display }
            catch (_: Exception) { if (id == serial) status = "Could not prepare this change." }
            finally { if (!submitted && id == serial) { job = null; working = false } }
        }
    }

    private fun commit(ticket: Long, id: Long, plan: Proposal) {
        status = "Applying approved edits…"
        Cad.exec("assistant.commit", JSONObject().put("ticket",ticket), quiet = true) { r ->
            if (id != serial) return@exec
            working = false
            if (r == null) {
                status = Cad.lastError ?: "Could not apply these edits."
                return@exec
            }
            undoAt = Cad.design
            val count = plan.descriptions.size
            val steps = JSONObject(plan.payload).getJSONArray("steps")
            record("Applied $count " + (if (count == 1) "change" else "changes") + " · one undo step",
                "Applied on the phone. Earlier target numbers are no longer valid. Steps: $steps")
            pending = null
            checkpoint = null
            resumeAuto = false
            draft = ""
            status = ""
            removeCopy(reviewCopy)
            reviewCopy = null
            Cad.selection.clear()
            if (r.optInt("after") > r.optInt("before") || Cad.scene.bodies.isEmpty() ||
                steps.getJSONObject(0).getString("op") in setOf("box", "cylinder", "sphere")) Cad.fit() else Cad.push()
        }
    }

    fun undo() {
        val stamp = undoAt ?: return
        if (!canUndo || !canUseDesign) return
        val id = ++serial
        working = true
        status = "Undoing…"
        Cad.exec("assistant.undo", stamp.json(), quiet = true) { r ->
            if (id != serial) return@exec
            working = false
            undoAt = null
            if (r != null) {
                Cad.selection.clear()
                Cad.push()
                status = "Undid the last assistant edit."
                val i = entries.indexOfLast { it.outcome.startsWith("Applied on the phone.") }
                if (i >= 0) entries[i] = entries[i].copy(result = status, outcome = "The last approved edits were undone.")
            } else status = Cad.lastError ?: "Undo unavailable."
        }
    }
}
