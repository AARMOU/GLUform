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

internal data class ChatEntry(val question: String, val answer: String, val result: String = "",
                              val usedImage: Boolean = false, val outcome: String = "", val calls: Int = 1)

/** Main-thread state. Each document and provider gets its own ephemeral conversation. */
internal class AssistantController(context: Context, private val scope: CoroutineScope) {
    private class Session(
        val info: RequestContext, val question: String, val context: JSONObject,
        val pictures: List<String>, val past: List<Exchange>, val model: CadDraft = CadDraft()
    )
    private var active: Session? = null
    private var checkpoint by mutableStateOf<Session?>(null)
    val paused get() = checkpoint != null
    val previewPlan get() = pending ?: checkpoint?.model?.let { if (it.inSketch) null else it.last }
    val resumeLabel get() = checkpoint?.let {
        if (current(it.info)) it.model.progress + (if (it.model.inSketch) " · sketch open" else "")
        else "Design or selection changed. Restore the picks or discard this draft."
    }.orEmpty()
    val requestBudget get() = if (allowFollowups && !readOnly) CommandBook.MAX_CALLS else 1

    private val app = context.applicationContext
    private val storage = ProviderStore(app)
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
    val canUseDesign get() = uid >= 0L && uid == Cad.design.uid && Cad.busy == 0 && Cad.sketch == null && Cad.form == null
    val canSend get() = provider != null && !settingsBusy && !working && pending == null &&
        (checkpoint?.let { current(it.info) } ?: draft.isNotBlank()) && canUseDesign &&
        (!shareSelection || Cad.selection.size <= CommandBook.PICKS)

    fun show() {
        visible = true
        designChanged(Cad.design.uid)
        if (loaded) return
        loaded = true
        settingsBusy = true
        scope.launch {
            try {
                provider = withContext(Dispatchers.IO) { storage.read() }
                remembered = provider != null
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                settingsError = "The saved connection could not be unlocked. Forget it or enter a key again."
            } finally {
                settingsBusy = false
                if (provider == null && visible) setup = true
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

    fun designChanged(next: Long) {
        if (uid == next) return
        clear()
        uid = next
    }

    fun clear() {
        stop()
        checkpoint = null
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
        active?.takeIf { it.model.count>0 && current(it.info) }?.let {
            checkpoint = it
            draft = ""
            photo = null
            shareView = false
        }
    }

    fun discard() {
        if (working) return
        checkpoint = null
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
        val call = ModelCall(report)
        report("ai.turn.begin","budget=$requestBudget resume=${saved!=null} readOnly=$read")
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
                val turn = CadTurn(info,book,read,multi,
                    valid = { id == serial && isActive && current(info) && canUseDesign },
                    native = { command, payload -> CadWorker.phone.query(command, payload) },
                    progress = { if (id == serial) status = it },report=report)
                val outcome = withTimeout(if (multi && !read) 720_000L else 180_000L) {
                    turn.run(context,session.model) { round, more, input ->
                        val checked = if (session.model.count > 0) " · ${session.model.progress}" else ""
                        status = "Request $round of $requestBudget$checked · ${service.uri.host}…"
                        val body = withContext(Dispatchers.Default) {
                            ModelApi.request(service,session.past,question,input,pictures,read,book,more)
                        }
                        if (id != serial || !current(info) || !canUseDesign) throw RequestFailure("The model or picks changed. Send again.")
                        withContext(Dispatchers.IO) { call.send(service,body,read,round) }
                    }
                }
                if (id != serial || !isActive || !current(info)) return@launch
                val proposal = outcome.proposal
                report("ai.turn.end","requests=${outcome.calls} paused=${outcome.paused} review=${proposal!=null} steps=${session.model.size}")
                if (entries.size >= 48) entries.removeAt(0)
                pending = proposal
                checkpoint = session.takeIf { outcome.paused }
                val sent = if (saved == null) question else addition.ifBlank { "Continue the draft" }
                entries.add(ChatEntry(sent, outcome.answer, usedImage = pictures.isNotEmpty(), calls = outcome.calls))
                draft = ""
                photo = null
                shareView = false
                status = when {
                    outcome.paused -> "Draft paused. Continue or add details below."
                    proposal != null -> ""
                    else -> "Reply only. No design changes."
                }
            } catch (_: TimeoutCancellationException) {
                call.stop()
                report("ai.turn.timeout","budget=$requestBudget")
                if (id == serial) status = "Provider timed out. No changes applied."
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
        record("Declined. No changes applied.")
        status = ""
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
            status = ""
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
