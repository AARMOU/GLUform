package com.gluform.app.assistant

import android.content.Context
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.gluform.app.Cad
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

internal data class ChatEntry(val question: String, val answer: String, val result: String = "",
                              val usedImage: Boolean = false, val outcome: String = "")

/** Main-thread state. Each document and provider gets its own ephemeral conversation. */
internal class AssistantController(context: Context, private val scope: CoroutineScope) {
    private val app = context.applicationContext
    private val storage = ProviderStore(app)
    private var loaded = false
    private var uid by mutableStateOf(-1L)
    private var serial = 0L
    private var request: ModelCall? = null
    private var job: Job? = null
    private var photo by mutableStateOf<String?>(null)
    private var undoAt by mutableStateOf<DesignStamp?>(null)
    val canUndo get() = undoAt == Cad.design && Cad.canUndo && Cad.busy == 0 && !working && pending == null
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
        draft.isNotBlank() && canUseDesign && (!shareSelection || Cad.selection.size <= 8)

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

    fun stop() {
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

    private fun targets() = Cad.selection.map { Target(it) }
    private fun current(context: RequestContext) = context.isCurrent(Cad.design, targets())
    fun fresh(p: Proposal) = current(p.context) && canUseDesign && !working

    fun send() {
        val service = provider ?: return
        if (!canSend) return
        val question = draft.trim()
        val info = RequestContext(Cad.design, if (shareSelection) targets() else emptyList(), shareSummary, shareSelection)
        val scene = Cad.scene
        val sketches = Cad.doc.optJSONArray("sketches")?.length() ?: 0
        val features = Cad.doc.optJSONArray("timeline")?.length() ?: 0
        val read = readOnly
        val includeView = shareView
        val image = photo
        val past = if (!historyEnabled) emptyList() else entries.takeLast(6).map {
            Exchange(it.question, listOf(it.answer, it.outcome).filter(String::isNotBlank).joinToString("\n"))
        }
        val id = ++serial
        val call = ModelCall()
        request = call
        working = true
        status = if (includeView) "Capturing the CAD view…" else "Preparing request…"
        job = scope.launch {
            try {
                val pictures = mutableListOf<String>()
                if (includeView) pictures.add(Attachments.view(checkNotNull(Cad.viewport)))
                if (image != null) pictures.add(image)
                val body = withContext(Dispatchers.Default) {
                    ModelApi.request(service, past, question, info.providerContext(scene, sketches, features), pictures, read)
                }
                if (!current(info) || !canUseDesign) throw RequestFailure("The model or picks changed. Send again.")
                status = "Waiting for ${service.uri.host}…"
                val reply = withTimeout(120_000L) {
                    withContext(Dispatchers.IO) { call.send(service, body, read) }
                }
                if (id != serial || !isActive || info.stamp.uid != Cad.design.uid) return@launch
                val proposal = reply.edits?.let { edits ->
                    try { CadTools.validate(edits, info) } catch (_: Exception) {
                        throw RequestFailure("Rejected an invalid or unsupported edit. Check the picks and ask for one change per body.")
                    }
                }
                if (!current(info)) throw RequestFailure("The design or selection changed. Send again with the current picks.")
                if (entries.size >= 48) entries.removeAt(0)
                pending = proposal
                entries.add(ChatEntry(question, reply.answer, usedImage = pictures.isNotEmpty()))
                draft = ""
                photo = null
                shareView = false
                status = if (proposal != null) "" else "Reply only. No design changes."
            } catch (_: TimeoutCancellationException) {
                call.stop()
                if (id == serial) status = "Provider timed out. No changes applied."
            } catch (e: CancellationException) { throw e }
            catch (e: RequestFailure) { if (id == serial) status = e.display }
            catch (_: Exception) { if (id == serial) status = "Could not finish the request. Check the view, picks and connection." }
            finally {
                if (id == serial) { request = null; working = false; job = null }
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
        val plan = pending ?: return
        if (!fresh(plan)) return
        val id = ++serial
        status = "Preparing a temporary model…"
        working = true
        Cad.previewAssistant(plan.payload) { result ->
            if (id != serial) return@previewAssistant
            working = false
            preview = result?.takeIf { current(plan.context) }
            status = if (preview == null) "Preview unavailable. Your design is unchanged." else ""
        }
    }

    fun apply() {
        val plan = pending ?: return
        if (!fresh(plan)) return
        val id = ++serial
        preview = null
        working = true
        status = "Applying approved edits…"
        Cad.exec("assistant.apply", JSONObject(plan.payload), quiet = true) { r ->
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
            if (steps.getJSONObject(0).getString("op") in setOf("box", "cylinder", "sphere")) Cad.fit() else Cad.push()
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
