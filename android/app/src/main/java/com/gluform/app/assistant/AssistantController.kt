package com.gluform.app.assistant

import android.annotation.SuppressLint
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.gluform.app.Cad
import com.gluform.app.Diagnostics
import com.gluform.app.DocumentTransfer
import java.io.File
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

/**
 * Main-thread state for the assistant. One per process, not per screen, so a paid job does not
 * depend on the activity staying alive. Jobs themselves live in [JobStore].
 */
internal class AssistantController private constructor(private val app: Context) {
    companion object {
        @SuppressLint("StaticFieldLeak") private var only: AssistantController? = null
        fun get(context: Context) = only ?: AssistantController(context.applicationContext).also { only = it }
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val storage = ProviderStore(app)
    private val store = JobStore(File(app.noBackupFilesDir,"ai-jobs-v1"))
    private val ledger = Ledger(File(app.noBackupFilesDir,"ai-usage-v1.jsonl"))
    private val prefs = app.getSharedPreferences("gluform-assistant",Context.MODE_PRIVATE)
    /** Jobs whose draft is still in memory and matches the open design. */
    private val live = HashMap<String,Job>()
    private var loaded = false
    private var request: ModelCall? = null
    private var task: kotlinx.coroutines.Job? = null
    private var lock = false
    private var undoAt by mutableStateOf<DesignStamp?>(null)

    // Settings
    var provider by mutableStateOf<Provider?>(null); private set
    var remembered by mutableStateOf(false); private set
    var visible by mutableStateOf(false)
    var setup by mutableStateOf(false)
    var settingsBusy by mutableStateOf(false); private set
    var settingsError by mutableStateOf("")
    var settingsNote by mutableStateOf("")

    // New request
    var kind by mutableStateOf(JobKind.NEW)
    var draft by mutableStateOf("")
    var reply by mutableStateOf("")
    var planFirst by mutableStateOf(true)
    var shareSelection by mutableStateOf(true)
    var shareSummary by mutableStateOf(false)
    var shareView by mutableStateOf(false)
    var historyEnabled by mutableStateOf(true)
    private var photo by mutableStateOf<String?>(null)
    val hasPhoto get() = photo != null

    // Current job
    private var currentJob by mutableStateOf<Job?>(null)
    private var version by mutableStateOf(0)
    /** Reading this also subscribes the screen to changes inside the job. */
    val job: Job? get() { revision; return currentJob }
    /** Screens read this, because a job object stays the same while its contents change. */
    val revision get() = version
    var saved by mutableStateOf<List<Job>>(emptyList()); private set
    var status by mutableStateOf(""); private set
    var working by mutableStateOf(false); private set
    var stopping by mutableStateOf(false); private set
    var pending by mutableStateOf<Proposal?>(null); private set
    var month by mutableStateOf<Ledger.Totals?>(null); private set
    var allTime by mutableStateOf<Ledger.Totals?>(null); private set

    val canUndo get() = undoAt != null && undoAt == Cad.design && Cad.canUndo && Cad.busy == 0 && !working && pending == null
    private val price get() = provider?.let { Prices.of(it.uri.host,it.model) }
    val askEstimate get() = Estimator.single(price)
    val planEstimate get() = Estimator.plan(price)
    val automatic get() = shareSelection && Cad.selection.isEmpty() && Cad.scene.bodies.size == 1
    /** A bigger part gets a short paid plan. A small change gets a free estimate. */
    val needsPlan get() = planFirst && kind != JobKind.ASK && (kind == JobKind.NEW || hasPhoto || draft.trim().length > 220)
    val blocker get() = when {
        Cad.design.uid < 0L -> "The design is opening."
        Cad.busy > 0 -> "GLUform is busy. Wait a moment."
        Cad.sketch != null || Cad.form != null -> "Hide AI and close the open tool first."
        else -> null
    }
    val canStart get() = provider != null && !settingsBusy && !working && currentJob == null && draft.isNotBlank() && blocker == null &&
        Cad.selection.size <= CommandBook.PICKS
    /** The draft belongs to the design on screen. */
    val attached get() = job?.let { it.saved == null && it.info.stamp == Cad.design } == true
    /** Saving under a new name must not change a design that a job still refers to. */
    val holdsDesign get() = currentJob != null && attached

    private val lockedText = "AI is working on this design. Stop it or wait until it finishes."
    init { Cad.editLock = { if (lock) lockedText else null } }

    // ---------- start-up ----------

    /** Safe to call more than once. Counts calls that were out when the app last died. */
    fun load() {
        if (loaded) return
        loaded = true
        settingsBusy = true
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    for (j in store.list()) {
                        if (j.calling != null) runner(j,null).settle(j)
                        if (j.state == JobState.RUNNING || j.state == JobState.PLANNING) {
                            j.state = JobState.PAUSED
                            j.message = "GLUform was closed while this was running. Your checked work is saved."
                            store.save(j)
                        }
                        store.copies(j).cleanInterruptedWrites()
                    }
                    store.prune()
                }
                refresh()
                provider = withContext(Dispatchers.IO) { storage.read() }
                remembered = provider != null
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { settingsError = "The saved connection could not be unlocked. Forget it or enter a key again." }
            finally {
                settingsBusy = false
                if (provider == null && visible) setup = true
            }
        }
    }

    fun show() {
        visible = true
        if (currentJob == null) kind = if (Cad.scene.bodies.isEmpty()) JobKind.NEW else JobKind.CHANGE
        load()
        if (loaded && !settingsBusy && provider == null) setup = true
    }

    private suspend fun refresh() {
        val (jobs,totals) = withContext(Dispatchers.IO) { store.list() to (ledger.month() to ledger.totals()) }
        saved = jobs
        month = totals.first
        allTime = totals.second
        version++
    }

    fun configure(config: Provider?, remember: Boolean) {
        if (working || settingsBusy) return
        settingsBusy = true
        settingsError = ""
        scope.launch {
            try {
                withContext(Dispatchers.IO) { storage.save(if (remember) config else null) }
                provider = config
                remembered = config != null && remember
                setup = false
                status = if (config == null) "Connection removed." else ""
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
                val cost = Prices.of(config.uri.host,config.model)
                val call = ModelCall(Diagnostics::event,used = { ledger.call("test",config.model,it,cost) },idleMs = 45_000,totalMs = 90_000)
                withContext(Dispatchers.IO) { call.test(config) }
                settingsNote = "Connected. Your key and model work. Tap Use provider."
            } catch (e: CancellationException) { throw e }
            catch (e: RequestFailure) { settingsNote = ""; settingsError = e.display }
            catch (_: Exception) { settingsNote = ""; settingsError = "The test could not run." }
            finally { settingsBusy = false; refresh() }
        }
    }

    // ---------- running ----------

    private fun say(line: String) {
        status = line
        currentJob?.takeIf { lock }?.let { JobService.update(app,listOf(line,it.spend.label()).joinToString(" · ")) }
    }

    /** One task at a time. [paid] work also holds the design and the foreground service. */
    private fun run(paid: Boolean, line: String, block: suspend () -> Unit) {
        if (working) return
        working = true
        stopping = false
        lock = true
        status = line
        if (paid) JobService.start(app,line)
        task = scope.launch {
            try { block() } catch (e: CancellationException) { status = "Stopped. Your checked work is saved."; throw e }
            catch (e: RequestFailure) { status = e.display }
            catch (e: Exception) {
                Diagnostics.event("ai.error","kind=${e.javaClass.simpleName}")
                status = "Something went wrong. Anything already checked is saved."
            } finally {
                request = null
                task = null
                lock = false
                if (Cad.message == lockedText) Cad.message = null
                working = false
                stopping = false
                if (paid) { JobService.stop(); tell() }
                version++
                scope.launch { refresh() }
            }
        }
    }

    /** Only when the owner is somewhere else. */
    private fun tell() {
        val j = currentJob ?: return
        if (Cad.foreground) return
        val cost = j.spend.label()
        when (j.state) {
            JobState.PLANNED -> JobService.result(app,"Your plan and price are ready",j.estimate?.label().orEmpty())
            JobState.READY -> JobService.result(app,"Your part is ready to review","Nothing is added until you approve it. $cost")
            JobState.ANSWERED -> JobService.result(app,"Your answer is ready",j.title)
            JobState.PAUSED -> JobService.result(app,"Your AI job is paused","${j.message.take(180)} $cost")
            else -> {}
        }
    }

    fun stop() {
        if (!working || stopping) return
        Diagnostics.event("ai.stop","steps=${currentJob?.draft?.size ?: 0}")
        stopping = true
        status = "Stopping…"
        request?.stop()
        task?.cancel()
    }

    private suspend fun online(): Boolean {
        val m = app.getSystemService(ConnectivityManager::class.java)
        fun ready(c: NetworkCapabilities?) = c != null && c.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            c.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        if (ready(m.getNetworkCapabilities(m.activeNetwork))) return true
        return withTimeoutOrNull(15 * 60_000L) {
            suspendCancellableCoroutine<Boolean> { wait ->
                val watch = object : ConnectivityManager.NetworkCallback() {
                    override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                        if (ready(caps) && wait.isActive) { runCatching { m.unregisterNetworkCallback(this) }; wait.resume(true) }
                    }
                }
                wait.invokeOnCancellation { runCatching { m.unregisterNetworkCallback(watch) } }
                m.registerDefaultNetworkCallback(watch)
            }
        } == true
    }

    private fun runner(job: Job, service: Provider?): JobRunner {
        val cost = Prices.of(job.host,job.model)
        val trace = System.nanoTime()
        val log: (String,String) -> Unit = { event,data -> Diagnostics.event(event,"turn=$trace $data") }
        return JobRunner(store,ledger,Cad.book,cost,
            native = { j,cmd,data -> check(j,cmd,data) },
            send = { body,readOnly,round,used ->
                val call = ModelCall(log,progress = { scope.launch { if (working && !stopping) say(if (it == "thinking") "Claude is thinking…" else "Claude is writing the next step…") } },used = used)
                request = call
                withContext(Dispatchers.IO) { call.send(checkNotNull(service),body,readOnly,round) }
            },online = ::online,valid = { job.info.stamp == Cad.design },
            note = { if (!stopping) say(it) },changed = { version++ },report = log)
    }

    private suspend fun check(job: Job, command: String, payload: String): JSONObject {
        val worker = CadWorker.phone
        if (command != "assistant.stage") return worker.query(command,payload)
        val reply = store.copies(job).check(payload,{ job.info.stamp == Cad.design },worker::query) { copy ->
            Diagnostics.event("ai.copy","saved=${copy != null} steps=${copy?.steps ?: 0}")
        }
        val open = reply.optJSONObject("result")?.optJSONObject("draft")?.optBoolean("sketch_open",true) ?: true
        if (reply.optBoolean("ok") && !open && Cad.foreground && !JSONObject(payload).has("query")) {
            // Shows the part growing. A failed picture never affects the job.
            runCatching { worker.preview(JSONObject(payload).getJSONObject("plan").toString()) }
                .onSuccess { Cad.showGhost(it) }.onFailure { if (it is CancellationException) throw it }
        }
        return reply
    }

    private suspend fun picture(plan: Proposal?) {
        if (plan == null) return
        runCatching { CadWorker.phone.preview(plan.payload) }.onSuccess { Cad.showGhost(it) }
            .onFailure { if (it is CancellationException) throw it }
    }

    // ---------- the owner's actions ----------

    private fun targets(): List<Target> {
        if (automatic) return listOf(Target("body",Cad.scene.bodies.single().name,-1,emptyList(),null))
        return Cad.selection.map { Target(it) }
    }

    /** First tap. Ends with an answer, or with a plan and price that wait for approval. */
    fun begin() {
        val service = provider ?: return
        if (!canStart) return
        if (CadWorker.phone.occupied) { status = "The last check is still stopping. Try again in a moment."; return }
        val ask = kind == JobKind.ASK
        val planned = needsPlan
        val share = shareSelection && kind != JobKind.NEW || shareSelection && Cad.selection.isNotEmpty()
        val info = RequestContext(Cad.design,if (share) targets() else emptyList(),shareSummary || ask,share || kind == JobKind.NEW,share && automatic)
        val scene = Cad.scene
        val document = Cad.doc
        val text = draft.trim()
        val photoNow = photo
        val view = shareView
        val type = kind
        val past = if (!historyEnabled) emptyList() else saved.filter { it.state in setOf(JobState.ANSWERED,JobState.APPLIED) }
            .take(4).reversed().map { Exchange(it.question,it.message.ifBlank { "Done." }.take(1500)) }
        undoAt = null
        run(ask || planned,if (ask) "Asking…" else "Getting ready…") {
            val pictures = mutableListOf<String>()
            if (view) pictures.add(Attachments.view(checkNotNull(Cad.viewport)))
            if (photoNow != null) pictures.add(photoNow)
            val context = withContext(Dispatchers.Default) {
                info.providerContext(scene,document.optJSONArray("sketches")?.length() ?: 0,document.optJSONArray("timeline")?.length() ?: 0)
            }
            val job = Job(Job.id(),System.currentTimeMillis(),type,text,info,context,past,pictures,service.uri.host,service.model)
            val base = store.base(job)
            check(base.parentFile!!.mkdirs())
            val copied = suspendCancellableCoroutine<Boolean> { w -> Cad.saveRecovery(base) { if (w.isActive) w.resume(it) } }
            // Without this copy the job could not be recovered, so do not spend anything.
            if (!copied || base.length() == 0L) {
                store.delete(job.id)
                throw RequestFailure("Could not save a starting copy of your design. Nothing was sent. Check free storage.")
            }
            currentJob = job
            live[job.id] = job
            val runner = runner(job,service)
            if (ask) {
                runner.answer(job,service)
                status = if (job.state == JobState.ANSWERED) "" else job.message
            } else {
                if (planned) runner.plan(job,service) else { job.plannedSteps = 3; job.state = JobState.PLANNED }
                job.estimate = Estimator.build(job.plannedSteps,Prices.of(job.host,job.model),withContext(Dispatchers.IO) { ledger.history(job.model) },job.pictures.size)
                withContext(Dispatchers.IO) { store.save(job) }
                status = ""
            }
            draft = ""
            photo = null
            shareView = false
        }
    }

    /** Starts an approved plan, or carries on with a paused or finished one. */
    fun proceed() {
        val service = provider ?: return
        val job = currentJob ?: return
        if (working || !attached || blocker != null) return
        val note = reply.trim()
        reply = ""
        pending = null
        val unplanned = job.state == JobState.PAUSED && job.draft.size == 0 && job.plannedSteps == 0
        run(true,"Starting…") {
            if (note.isNotEmpty()) {
                if (job.state == JobState.PLANNED || unplanned) job.changes = listOf(job.changes,note).filter { it.isNotBlank() }.joinToString("\n")
                else {
                    val details = job.context.optJSONArray("user_clarifications") ?: JSONArray()
                    details.put(note.take(3000))
                    if (details.length() > 6) details.remove(0)
                    job.context.put("user_clarifications",details)
                }
            }
            val runner = runner(job,service)
            if (unplanned) {
                runner.plan(job,service)
                job.estimate = Estimator.build(job.plannedSteps,Prices.of(job.host,job.model),withContext(Dispatchers.IO) { ledger.history(job.model) },job.pictures.size)
                withContext(Dispatchers.IO) { store.save(job) }
                status = ""
                return@run
            }
            val plan = runner.build(job,service)
            pending = plan
            status = if (plan == null) "" else "Ready. Look it over, then add it to your design."
            if (Cad.foreground) picture(plan)
        }
    }

    /** Uses what has been checked so far. Free. */
    fun useChecked() {
        val job = currentJob ?: return
        if (working || !attached) return
        run(false,"Checking on this phone. This is free.") {
            val plan = runner(job,null).wrapUp(job)
            pending = plan
            status = if (plan == null) "There is no finished step to use yet." else "These steps are checked. The part may be incomplete."
            picture(plan)
        }
    }

    fun review() { pending?.let { plan -> if (!working && Cad.ghost == null) run(false,"Loading the preview…") { picture(plan); status = "" } } }
    fun back() { if (!working) { pending = null; Cad.showGhost(null); status = "" } }

    fun fresh(p: Proposal) = attached && p.context.stamp == Cad.design && blocker == null && !working

    fun apply() {
        val plan = pending ?: return
        val job = currentJob ?: return
        if (!fresh(plan)) return
        run(false,"Adding it to your design…") {
            val ticket = CadWorker.phone.prepare(plan.payload)
            if (job.info.stamp != Cad.design) {
                CadWorker.phone.discard(ticket)
                throw RequestFailure("The design changed, so nothing was added. Your result is still saved.")
            }
            val result = suspendCancellableCoroutine<JSONObject?> { w ->
                Cad.exec("assistant.commit",JSONObject().put("ticket",ticket),quiet = true) { if (w.isActive) w.resume(it) }
            } ?: throw RequestFailure("Could not add it. Your result is still saved. " + Cad.lastError.orEmpty())
            undoAt = Cad.design
            job.state = JobState.APPLIED
            job.message = "Added to the design: ${plan.descriptions.size} steps."
            withContext(Dispatchers.IO) { store.save(job) }
            live.remove(job.id)
            currentJob = null
            pending = null
            Cad.showGhost(null)
            Cad.selection.clear()
            if (result.optInt("after") >= result.optInt("before")) Cad.fit() else Cad.push()
            status = "Added. Save your design from the top bar. One Undo removes the whole change."
            kind = JobKind.CHANGE
        }
    }

    fun undo() {
        val stamp = undoAt ?: return
        if (!canUndo || blocker != null) return
        run(false,"Undoing…") {
            val ok = suspendCancellableCoroutine<JSONObject?> { w -> Cad.exec("assistant.undo",stamp.json(),quiet = true) { if (w.isActive) w.resume(it) } } != null
            undoAt = null
            Cad.selection.clear()
            Cad.push()
            status = if (ok) "Removed the last AI change. It is still in Saved AI work." else Cad.lastError ?: "Undo unavailable."
        }
    }

    /** Puts the job away. It stays in Saved AI work. */
    fun close() {
        if (working) return
        currentJob = null
        pending = null
        reply = ""
        status = ""
        Cad.showGhost(null)
        scope.launch { refresh() }
    }

    fun delete(job: Job) {
        if (working) return
        if (currentJob?.id == job.id) close()
        live.remove(job.id)
        scope.launch {
            val gone = withContext(Dispatchers.IO) { store.delete(job.id) }
            if (!gone) status = "Could not delete this job."
            refresh()
        }
    }

    /** True when opening a saved job would replace unsaved changes. */
    fun replacesWork(job: Job) = !inMemory(job) && Cad.dirty && (Cad.doc.optJSONArray("timeline")?.length() ?: 0) > 0
    private fun inMemory(job: Job) = live[job.id]?.info?.stamp == Cad.design

    fun open(entry: Job) {
        if (working) return
        undoAt = null
        pending = null
        Cad.showGhost(null)
        val kept = live[entry.id]?.takeIf { inMemory(entry) }
        if (kept != null || entry.state == JobState.ANSWERED) {
            currentJob = kept ?: entry
            if (kept?.state == JobState.READY) { pending = kept.draft.last; review() }
            status = ""
            return
        }
        run(false,"Opening your saved work…") {
            val job = withContext(Dispatchers.IO) { store.load(entry.id) } ?: throw RequestFailure("This saved job could not be read.")
            val base = store.base(job)
            if (base.length() == 0L) throw RequestFailure("The starting design for this job is missing. Use Save as .sc instead.")
            lock = false
            val opened = suspendCancellableCoroutine<Boolean> { w -> Cad.exec("doc.open",JSONObject().put("path",base.absolutePath)) { if (w.isActive) w.resume(it != null) } }
            lock = true
            if (!opened) throw RequestFailure("Could not open the starting design for this job.")
            job.info = job.info.copy(stamp = Cad.design)
            if (!runner(job,null).restore(job)) throw RequestFailure("The saved steps could not be checked again. Use Save as .sc instead.")
            live[job.id] = job
            currentJob = job
            if (job.state == JobState.READY || job.state == JobState.APPLIED) {
                job.state = JobState.READY
                pending = job.draft.last
            }
            withContext(Dispatchers.IO) { store.save(job) }
            picture(job.draft.localReview)
            status = ""
        }
    }

    /** A different design was opened. Paid work stays saved with its own copy. */
    fun designChanged() {
        if (working) return
        if (currentJob != null && !attached && currentJob?.state != JobState.ANSWERED) close()
        if (Cad.scene.bodies.isEmpty() && kind == JobKind.CHANGE) kind = JobKind.NEW
    }

    fun copyOf(job: Job) = store.copies(job).latest()
    fun exportCopy(id: String, to: Uri) {
        scope.launch {
            status = try {
                withContext(Dispatchers.IO) {
                    val file = checkNotNull(store.copies(checkNotNull(store.load(id))).latest()).file
                    DocumentTransfer.send(file,{ app.contentResolver.openOutputStream(to,"wt") },{ app.contentResolver.openInputStream(to) })
                }
                "Saved a separate .sc design. Open it from File."
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { "Could not save the copy. It is still in Saved AI work." }
        }
    }

    fun reference(uri: Uri?) {
        if (working) return
        if (uri == null) { photo = null; return }
        run(false,"Preparing photo…") {
            photo = try { withContext(Dispatchers.IO) { Attachments.reference(app.contentResolver,uri) } }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) { throw RequestFailure("Choose a PNG, JPEG or WebP under 16 MB.") }
            status = "Photo added."
        }
    }

    var askedNotifications: Boolean
        get() = prefs.getBoolean("asked-notifications",false)
        set(v) { prefs.edit().putBoolean("asked-notifications",v).apply() }
}
